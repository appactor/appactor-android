package com.appactor.android.storage

import android.content.Context
import android.content.SharedPreferences
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorIntegrationIdentifier
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal val AD_TYPES = listOf(AppActorIntegrationIdentifier.GpsAdid.wireValue, AppActorIntegrationIdentifier.FireAdid.wireValue)
internal const val MAX_AD_USERS = 7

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
) : AppActorAttributeQueueStore {
    private val preferences = context.getSharedPreferences(
        "${PREFS_NAME}_${AppActorCacheResource.apiKeyScopeHash(apiKey)}", Context.MODE_PRIVATE,
    )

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

    override fun load(appUserId: String): AppActorQueuedAttributeMutation? {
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
                keepHasAttribution = isSavingMutation && clean?.attribution != null,
            )
        }.apply()
    }

    override fun pendingAppUserIds(): List<String> {
        return preferences.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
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
                keepHasAttribution = null,
            )
        }.apply()
    }

    override fun clearAll() {
        preferences.edit().clear().apply()
    }

    private fun key(appUserId: String): String = "$KEY_PREFIX$appUserId"

    private fun fingerprintKey(appUserId: String): String = "$FINGERPRINT_PREFIX$appUserId"

    private fun trimToMaxUsers(
        editor: SharedPreferences.Editor,
        keepAppUserId: String,
        willHaveRecord: Boolean,
        updatingPendingKey: Boolean,
        keepHasAttribution: Boolean?,
    ) {
        val userIds = preferences.all.keys
            .mapNotNull(::appUserIdForStoredKey)
            .toMutableSet()
        if (willHaveRecord) {
            userIds.add(keepAppUserId)
        } else {
            userIds.remove(keepAppUserId)
        }
        val overflow = userIds.size - MAX_USERS
        if (overflow <= 0) return
        // Evict users WITHOUT a pending mutation first (fingerprint-only), so a
        // lingering fingerprint never pushes out a not-yet-delivered pending bucket.
        val pendingUserIds = preferences.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .toSet()
        // Keep the last ad owners plus one current opt-out even when the regular
        // queue fills offline. At most one extra regular slot is needed.
        val tracked = advertisingUsers.toSet()
        val revocations = pendingUserIds.filter { it != keepAppUserId && load(it)?.revokesAdvertising == true }
            .sortedByDescending { it in tracked }.take(MAX_AD_USERS + 1)
        val evicted = userIds
            .filterNot { it == keepAppUserId || it in revocations }
            .sortedWith(compareBy({ it in pendingUserIds }, { it }))
            .take(overflow)
        evicted.forEach { appUserId ->
            editor.remove(key(appUserId))
            editor.remove(fingerprintKey(appUserId))
        }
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
        editor: SharedPreferences.Editor,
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
        const val MAX_USERS = 8
    }
}
