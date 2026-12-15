package com.appactor.android.storage

import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorIntegrationIdentifier
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal val AD_TYPES = listOf(AppActorIntegrationIdentifier.GpsAdid.wireValue, AppActorIntegrationIdentifier.FireAdid.wireValue)
internal val CONSENT_KEYS = setOf(
    AppActorAttributeReservedKeys.limitAdTracking,
    AppActorAttributeReservedKeys.adUserData,
    AppActorAttributeReservedKeys.adPersonalization,
    AppActorAttributeReservedKeys.tcString,
)

internal interface AppActorAttributeQueueStore {
    fun load(appUserId: String): AppActorQueuedAttributeMutation?
    fun save(appUserId: String, mutation: AppActorQueuedAttributeMutation?)
    fun pendingAppUserIds(): List<String>
    fun loadDeliveredAttributionUserIds(): Set<String>
    fun saveDeliveredAttributionUserIds(userIds: Set<String>)
    /** Fingerprint of the last successfully delivered automatic device-attribute bucket. */
    fun loadProfileContextFingerprint(appUserId: String): String?
    fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?)
    var advertisingUsers: List<String>
    fun enqueueAdRevocations(users: List<String>) {
        for (user in users) save(user, (load(user) ?: AppActorQueuedAttributeMutation()).revokingAdvertising())
    }
    fun clearAll()
}

@Serializable
internal data class AppActorQueuedAttributeMutation(
    val attributes: Map<String, JsonElement> = emptyMap(),
    val unsetAttributes: List<String> = emptyList(),
    val integrationIdentifiers: Map<String, String> = emptyMap(),
    val unsetIntegrationIdentifiers: List<String> = emptyList(),
    val attribution: AppActorAttributionRequestDTO? = null,
) {
    val revokesAdvertising: Boolean
        get() = attributes[AppActorAttributeReservedKeys.limitAdTracking] == JsonPrimitive("true") &&
            unsetIntegrationIdentifiers.containsAll(AD_TYPES)

    fun revokingAdvertising() = copy(
        attributes = attributes + (AppActorAttributeReservedKeys.limitAdTracking to JsonPrimitive("true")),
        unsetAttributes = unsetAttributes - AppActorAttributeReservedKeys.limitAdTracking,
        integrationIdentifiers = integrationIdentifiers - AD_TYPES.toSet(),
        unsetIntegrationIdentifiers = (AD_TYPES + unsetIntegrationIdentifiers).distinct(),
    )

    val hasConsent: Boolean
        get() = attributes.keys.any { it in CONSENT_KEYS } || unsetAttributes.any { it in CONSENT_KEYS }

    fun privacyOnly() = AppActorQueuedAttributeMutation(
        attributes = attributes.filterKeys { it in CONSENT_KEYS },
        unsetAttributes = unsetAttributes.filter { it in CONSENT_KEYS },
        unsetIntegrationIdentifiers = unsetIntegrationIdentifiers.filter { it in AD_TYPES },
    )

    fun isEmpty(): Boolean =
        attributes.isEmpty() &&
            unsetAttributes.isEmpty() &&
            integrationIdentifiers.isEmpty() &&
            unsetIntegrationIdentifiers.isEmpty() &&
            attribution == null
}

internal class AppActorSharedPrefsAttributeQueueStore(
    context: Context,
    apiKey: String,
    directory: File = AppActorProjectStorage.open(context, apiKey),
) : AppActorAttributeQueueStore {
    private val preferences = context.appActorPreferences(
        "${PREFS_NAME}_${AppActorCacheResource.apiKeyScopeHash(apiKey)}",
        directory,
    ) { key, value ->
        if (!key.startsWith(KEY_PREFIX)) value else runCatching {
            val json = AppActorBackendJson.instance
            json.encodeToString(json.decodeFromString<AppActorQueuedAttributeMutation>(value).sanitized())
        }.getOrNull()
    }

    init {
        // The old file has no project metadata. Never assign its contents to the first
        // project configured after upgrade, and discard any legacy plaintext ad IDs.
        val legacy = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (legacy.all.isNotEmpty()) legacy.edit().clear().apply()
    }

    override var advertisingUsers: List<String>
        get() = preferences.getString(ADVERTISING_USERS_KEY, null)?.let {
            runCatching { AppActorBackendJson.instance.decodeFromString<List<String>>(it) }.getOrNull()
        }.orEmpty()
        set(value) {
            val editor = preferences.edit()
            if (value.isEmpty()) editor.remove(ADVERTISING_USERS_KEY)
            else editor.putString(ADVERTISING_USERS_KEY, AppActorBackendJson.instance.encodeToString(value))
            editor.apply()
        }

    // Record the complete, idempotent LAT operation separately. The owner survives a
    // restart even if only part of the regular mutation was delivered.
    private val pendingRevocations: Set<String>
        get() = preferences.getStringSet(PENDING_REVOCATIONS_KEY, null).orEmpty()

    override fun enqueueAdRevocations(users: List<String>) {
        // One durable write before any delivery. A process exit must not strand later owners.
        preferences.edit().putStringSet(PENDING_REVOCATIONS_KEY, pendingRevocations + users).apply()
    }

    override fun load(appUserId: String): AppActorQueuedAttributeMutation? {
        val pending = readMutation(appUserId)
        if (appUserId !in pendingRevocations) return pending
        return (pending ?: AppActorQueuedAttributeMutation()).revokingAdvertising()
    }

    private fun readMutation(appUserId: String): AppActorQueuedAttributeMutation? {
        val payload = preferences.getString(key(appUserId), null) ?: return null
        val stored = runCatching {
            AppActorBackendJson.instance.decodeFromString<AppActorQueuedAttributeMutation>(payload)
        }.getOrNull()
        val clean = stored?.sanitized()?.takeUnless { it.isEmpty() }
        if (clean == null) {
            preferences.edit().remove(key(appUserId)).apply()
        } else if (clean != stored) {
            preferences.edit().putString(key(appUserId), AppActorBackendJson.instance.encodeToString(clean)).apply()
        }
        return clean
    }

    // Also enforce the boundary on writes so new producers cannot persist advertising IDs.
    private fun AppActorQueuedAttributeMutation.sanitized(): AppActorQueuedAttributeMutation {
        val direct = integrationIdentifiers.filterKeys { AppActorAttributesValidation.advertisingIdentifier(it) == null }
        val deletes = unsetIntegrationIdentifiers.mapNotNull { key ->
            when (val ad = AppActorAttributesValidation.advertisingIdentifier(key)) {
                AppActorIntegrationIdentifier.Idfa -> null
                null -> key
                else -> ad.wireValue
            }
        }.distinct()
        // Standalone writes and explicit deletions take precedence over older nested IDs.
        val nested = attribution?.identifiers.orEmpty().filter { (key, value) ->
            AppActorAttributesValidation.isSafeAttributionKey(key) && key !in deletes &&
                runCatching {
                    AppActorAttributesValidation.validateIntegrationIdentifierType(key)
                    AppActorAttributesValidation.validateIntegrationIdentifierValue(value)
                }.isSuccess
        }
        return copy(
            attributes = attributes.filterKeys { AppActorAttributesValidation.advertisingIdentifier(it) == null },
            integrationIdentifiers = nested + direct,
            unsetIntegrationIdentifiers = deletes,
            attribution = attribution?.copy(
                identifiers = emptyMap(),
                metadata = attribution.metadata.filterKeys(AppActorAttributesValidation::isSafeAttributionKey),
            ),
        )
    }

    override fun save(appUserId: String, mutation: AppActorQueuedAttributeMutation?) {
        val clean = mutation?.sanitized()
        val pendingKey = key(appUserId)
        val isSavingMutation = clean != null && !clean.isEmpty()
        preferences.edit().apply {
            val revocations = pendingRevocations
            if (clean?.revokesAdvertising == true) {
                putStringSet(PENDING_REVOCATIONS_KEY, revocations + appUserId)
            } else if (appUserId in revocations) {
                putStringSet(PENDING_REVOCATIONS_KEY, revocations - appUserId)
            }
            if (!isSavingMutation) {
                remove(pendingKey)
            } else {
                putString(pendingKey, AppActorBackendJson.instance.encodeToString(clean))
            }
            trimToMaxUsers(
                editor = this,
                keepAppUserId = appUserId,
                willHaveRecord = isSavingMutation,
                updatingPendingKey = true,
                mutation = clean,
            )
        }.apply()
    }

    override fun pendingAppUserIds(): List<String> {
        return preferences.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .union(pendingRevocations)
            .sorted()
    }

    override fun loadDeliveredAttributionUserIds(): Set<String> {
        val payload = preferences.getString(DELIVERED_ATTRIBUTION_USERS_KEY, null) ?: return emptySet()
        return runCatching {
            AppActorBackendJson.instance.decodeFromString<List<String>>(payload).toSet()
        }.getOrElse { emptySet() }
    }

    override fun saveDeliveredAttributionUserIds(userIds: Set<String>) {
        preferences.edit().apply {
            if (userIds.isEmpty()) {
                remove(DELIVERED_ATTRIBUTION_USERS_KEY)
            } else {
                putString(DELIVERED_ATTRIBUTION_USERS_KEY, AppActorBackendJson.instance.encodeToString(userIds.sorted()))
            }
        }.apply()
    }

    override fun loadProfileContextFingerprint(appUserId: String): String? =
        preferences.getString(fingerprintKey(appUserId), null)

    override fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?) {
        preferences.edit().apply {
            if (fingerprint == null) {
                remove(fingerprintKey(appUserId))
            } else {
                putString(fingerprintKey(appUserId), fingerprint)
            }
            trimToMaxUsers(
                editor = this,
                keepAppUserId = appUserId,
                willHaveRecord = fingerprint != null,
                updatingPendingKey = false,
                mutation = null,
            )
        }.apply()
    }

    override fun clearAll() {
        preferences.edit().clear().apply()
    }

    private fun key(appUserId: String): String = "$KEY_PREFIX$appUserId"

    private fun fingerprintKey(appUserId: String): String = "$FINGERPRINT_PREFIX$appUserId"

    private fun trimToMaxUsers(
        editor: AppActorDevicePreferences.Editor,
        keepAppUserId: String,
        willHaveRecord: Boolean,
        updatingPendingKey: Boolean,
        mutation: AppActorQueuedAttributeMutation?,
    ) {
        val records = preferences.all
        val userIds = records.keys.mapNotNull(::appUserIdForStoredKey).toMutableSet()
        val pendingUserIds = records.keys.filter { it.startsWith(KEY_PREFIX) }.map { it.removePrefix(KEY_PREFIX) }.toSet()
        val keepOtherRecord = if (updatingPendingKey) fingerprintKey(keepAppUserId) in records
            else keepAppUserId in pendingUserIds
        if (willHaveRecord || keepOtherRecord) {
            userIds.add(keepAppUserId)
            // Writes can share a millisecond, and the device clock may move backwards.
            val last = userIds.maxOfOrNull { updatedAtMillis(records, it) } ?: 0L
            editor.putLong(UPDATED_PREFIX + keepAppUserId, maxOf(System.currentTimeMillis(), last + 1))
        } else {
            userIds.remove(keepAppUserId)
            editor.remove(UPDATED_PREFIX + keepAppUserId)
        }
        if (userIds.size <= MAX_USERS) return

        // Only regular payloads and fingerprints consume slots. Never remove a consent
        // change or advertising delete to make room for a newer profile.
        val regular = userIds.filter { id ->
            val pending = if (id == keepAppUserId && updatingPendingKey) mutation else load(id)
            val fingerprint = if (id == keepAppUserId && !updatingPendingKey) willHaveRecord
                else fingerprintKey(id) in records
            fingerprint || (pending != null && pending != pending.privacyOnly())
        }
        val overflow = regular.size - MAX_USERS
        if (overflow <= 0) return
        val evicted = regular.filterNot { it == keepAppUserId }
            .sortedWith(compareBy({ it in pendingUserIds }, { updatedAtMillis(records, it) }))
            .take(overflow)
        evicted.forEach { appUserId ->
            val retained = load(appUserId)?.privacyOnly()
            if (retained == null || retained.isEmpty()) editor.remove(key(appUserId))
            else editor.putString(key(appUserId), AppActorBackendJson.instance.encodeToString(retained))
            editor.remove(fingerprintKey(appUserId))
            editor.remove(UPDATED_PREFIX + appUserId)
        }
        val keepHasAttribution = mutation?.attribution != null
        pruneDeliveredAttributionUsersAfterEviction(
            editor = editor,
            evicted = evicted.toSet(),
            pendingUserIds = pendingUserIds + if (updatingPendingKey && keepHasAttribution == true) setOf(keepAppUserId) else emptySet(),
            keepAppUserId = keepAppUserId,
            updatingPendingKey = updatingPendingKey,
            keepHasAttribution = keepHasAttribution,
        )
    }

    private fun pruneDeliveredAttributionUsersAfterEviction(
        editor: AppActorDevicePreferences.Editor,
        evicted: Set<String>,
        pendingUserIds: Set<String>,
        keepAppUserId: String,
        updatingPendingKey: Boolean,
        keepHasAttribution: Boolean?,
    ) {
        if (!preferences.contains(DELIVERED_ATTRIBUTION_USERS_KEY)) return
        val anyRemainingHasAttribution = (pendingUserIds - evicted).any { id ->
            if (updatingPendingKey && id == keepAppUserId) {
                keepHasAttribution == true
            } else {
                load(id)?.attribution != null
            }
        }
        if (!anyRemainingHasAttribution) {
            editor.remove(DELIVERED_ATTRIBUTION_USERS_KEY)
            return
        }
        val currentDelivered = loadDeliveredAttributionUserIds()
        val nextDelivered = currentDelivered - evicted
        if (nextDelivered != currentDelivered) {
            if (nextDelivered.isEmpty()) {
                editor.remove(DELIVERED_ATTRIBUTION_USERS_KEY)
            } else {
                editor.putString(
                    DELIVERED_ATTRIBUTION_USERS_KEY,
                    AppActorBackendJson.instance.encodeToString(nextDelivered.sorted()),
                )
            }
        }
    }

    private fun updatedAtMillis(records: Map<String, *>, id: String): Long =
        records[UPDATED_PREFIX + id] as? Long ?: 0L

    private fun appUserIdForStoredKey(key: String): String? {
        return when {
            key.startsWith(KEY_PREFIX) -> key.removePrefix(KEY_PREFIX)
            key.startsWith(FINGERPRINT_PREFIX) -> key.removePrefix(FINGERPRINT_PREFIX)
            else -> null
        }
    }

    private companion object {
        const val PREFS_NAME = "appactor_attribute_queue"
        const val KEY_PREFIX = "pending:"
        const val FINGERPRINT_PREFIX = "profile_fp:"
        const val DELIVERED_ATTRIBUTION_USERS_KEY = "delivered_attribution_users"
        const val ADVERTISING_USERS_KEY = "advertising_users"
        const val PENDING_REVOCATIONS_KEY = "pending_ad_revocations"
        const val UPDATED_PREFIX = "updated:"
        const val MAX_USERS = 8
    }
}
