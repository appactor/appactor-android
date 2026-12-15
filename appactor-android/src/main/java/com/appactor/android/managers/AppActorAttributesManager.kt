package com.appactor.android.managers

import android.os.Build
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import com.appactor.android.backend.dto.clippedToServerLimits
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationIdentifierRequestDTO
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorAttribution
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorIso8601
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AD_TYPES
import com.appactor.android.storage.CONSENT_KEYS
import com.appactor.android.storage.AppActorAttributeQueueStore
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorQueuedAttributeMutation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

internal const val RECEIPT_FLUSH_TIMEOUT_MS = 2_500L

internal class AppActorAttributesManager(
    private val backendClient: AppActorBackendClient,
    private val queueStore: AppActorAttributeQueueStore,
    private val identityStore: AppActorIdentityStore,
    private val packageName: String,
    private val appVersionProvider: () -> String?,
    private val platformInfoProvider: () -> AppActorPlatformInfo? = { null },
    private val appBuildProvider: () -> String? = { null },
    private val advertisingIdProvider: () -> AdvertisingInfo? = { null },
    private val appSetIdProvider: () -> String? = { null },
    private val countryProvider: () -> String?,
) {
    private val queueMutex = Mutex()
    // A later collection or manual change supersedes a slow Play Services lookup.
    private val advertisingRevision = AtomicLong()
    // One flush per user at a time: concurrent flushes of a queue would send it twice, and a
    // DELETE could overtake the PATCH that creates the user on the server and find no user.
    private val flushMutexes = mutableMapOf<String, Mutex>()
    // Set by reset() through clearQueue(). A write or flush still running for the old session
    // must not put anything back into the store the next session uses.
    private var isCleared = false

    suspend fun setAttributes(
        appUserId: String,
        attributes: Map<String, AppActorAttributeValue?>,
        allowReservedKeys: Boolean = false,
    ) {
        val normalized = normalizeAttributes(attributes, allowReservedKeys)
        if (normalized.isEmpty()) return
        enqueueNormalizedAttributes(appUserId, normalized)
        flushPending(appUserId)
    }

    suspend fun setAttribute(
        appUserId: String,
        key: String,
        value: AppActorAttributeValue,
    ) {
        setAttributes(appUserId, mapOf(key to value))
    }

    suspend fun unsetAttribute(
        appUserId: String,
        key: String,
        allowReservedKey: Boolean = false,
    ) {
        val normalized = if (allowReservedKey) {
            AppActorAttributesValidation.normalizeReservedKey(key)
        } else {
            AppActorAttributesValidation.normalizeCustomKey(key)
        }
        enqueue(appUserId) { existing ->
            existing.copy(
                attributes = existing.attributes - normalized,
                unsetAttributes = existing.unsetAttributes + normalized,
            )
        }
        flushPending(appUserId)
    }

    suspend fun setReservedString(
        appUserId: String,
        key: String,
        value: String?,
    ) {
        if (value.isNullOrBlank()) {
            unsetAttribute(appUserId = appUserId, key = key, allowReservedKey = true)
        } else {
            setAttributes(
                appUserId = appUserId,
                attributes = mapOf(key to AppActorAttributeValue.string(value)),
                allowReservedKeys = true,
            )
        }
    }

    suspend fun setIntegrationIdentifier(
        appUserId: String,
        type: String,
        value: String?,
        isCurrent: () -> Boolean = { true },
    ) {
        val normalizedType = AppActorAttributesValidation.normalizeIntegrationIdentifierType(type)
        if (normalizedType == AppActorIntegrationIdentifier.Idfa.wireValue) return
        if (value == null || value.isEmpty()) {
            unsetIntegrationIdentifier(appUserId = appUserId, type = normalizedType)
            return
        }
        AppActorAttributesValidation.validateIntegrationIdentifierValue(value)
        if (isAdvertisingId(normalizedType)) {
            val revision = advertisingRevision.incrementAndGet()
            sendAdvertisingId(appUserId, normalizedType, value, revision, isCurrent)
            return
        }
        enqueue(appUserId) { existing ->
            existing.copy(
                integrationIdentifiers = existing.integrationIdentifiers + (normalizedType to value),
                unsetIntegrationIdentifiers = existing.unsetIntegrationIdentifiers - normalizedType,
            )
        }
        flushPending(appUserId)
    }

    suspend fun unsetIntegrationIdentifier(
        appUserId: String,
        type: String,
    ) {
        val normalizedType = AppActorAttributesValidation.normalizeIntegrationIdentifierType(type)
        if (normalizedType == AppActorIntegrationIdentifier.Idfa.wireValue) return
        if (isAdvertisingId(normalizedType)) advertisingRevision.incrementAndGet()
        enqueue(appUserId) { it.withoutIdentifier(normalizedType) }
        flushPending(appUserId)
    }

    private fun AppActorQueuedAttributeMutation.withoutIdentifier(type: String) = copy(
        integrationIdentifiers = integrationIdentifiers - type,
        unsetIntegrationIdentifiers = unsetIntegrationIdentifiers + type,
    )

    private fun isAdvertisingId(type: String) =
        AppActorAttributesValidation.advertisingIdentifier(type) != null

    // Receipts can originate from the billing listener, a retry, or a bulk sync.
    // Wait only for this receipt's owner. Never stamp another user's receipt with this device's profile.
    suspend fun prepareForReceipt(
        appUserId: String,
        timeoutMillis: Long = RECEIPT_FLUSH_TIMEOUT_MS,
        collectProfile: Boolean = true,
    ) {
        try {
            withTimeoutOrNull(timeoutMillis) {
                if (collectProfile && identityStore.currentAppUserId == appUserId) {
                    collectAutomaticProfileContext(appUserId, flushUnchanged = true)
                } else {
                    flushPending(appUserId)
                }
            }
        } catch (error: Exception) {
            throwIfCancellation(error)
            AppActorLogger.debug("Attribute delivery deferred before receipt.")
        }
    }

    suspend fun collectAutomaticProfileContext(appUserId: String, flushUnchanged: Boolean = false) {
        val normalized = normalizeAttributes(buildAutomaticProfileContextAttributes(), allowReservedKeys = true)
        if (normalized.isEmpty()) return
        // Change-detection: skip the redundant per-launch PATCH when the device context is
        // identical to what was last confirmed delivered for this user.
        val fingerprint = profileContextFingerprint(normalized)
        if (queueStore.loadProfileContextFingerprint(appUserId) == fingerprint) {
            if (flushUnchanged) flushPending(appUserId)
            AppActorLogger.debug("Automatic profile context unchanged since last delivery; skipping attribute write.")
            return
        }
        enqueueNormalizedAttributes(appUserId, normalized)
        try {
            // Persist the fingerprint only once nothing is left to send, so a transient failure
            // re-sends. A context key the server rejected was dropped and would only fail again.
            if (flushPending(appUserId)) {
                withOpenQueue { queueStore.saveProfileContextFingerprint(appUserId, fingerprint) }
            }
        } catch (throwable: Throwable) {
            if (throwable is CancellationException || throwable is VirtualMachineError) throw throwable
            dropQueuedAttributeValues(
                appUserId = appUserId,
                attributes = normalized.mapNotNull { (key, value) ->
                    value?.let { key to it }
                }.toMap(),
            )
            AppActorLogger.debug("Automatic profile context failed permanently; pending context was dropped.")
        }
    }

    private suspend fun <T> readPlayId(read: () -> T?): T? =
        withTimeoutOrNull(2_500L) { runInterruptible(Dispatchers.IO, read) }

    suspend fun collectDeviceIdentifiers(appUserId: String, isCurrent: () -> Boolean = { true }) {
        if (!isCurrent()) return
        val revision = advertisingRevision.incrementAndGet()
        val advertising = readPlayId(advertisingIdProvider)
        if (!isCurrent()) return
        if (advertising != null && (advertising.limitAdTracking || advertising.id != null)) {
            val limited = advertising.limitAdTracking
            val users = queueAdvertisingPreference(appUserId, limited, revision, isCurrent)
            if (limited) flushRevocations(users)
        }
        collectAutomaticProfileContext(appUserId)
        if (!isCurrent()) return
        val appSetId = readPlayId(appSetIdProvider)
        if (!isCurrent()) return
        val ids = buildMap {
            put("appactor_install_id", identityStore.installId)
            appSetId?.let { put(AppActorIntegrationIdentifier.AppSetId.wireValue, it) }
        }
        enqueue(appUserId) { it.withIdentifiers(ids) }
        if (advertising?.id == null || advertising.limitAdTracking) {
            flushPending(appUserId)
            return
        }
        sendAdvertisingId(appUserId, advertising.type.wireValue, advertising.id, revision, isCurrent)
    }

    // Save all opt-outs before any network work. No advertising value is part of this queue.
    private suspend fun queueAdvertisingPreference(
        appUserId: String,
        limited: Boolean,
        revision: Long,
        isCurrent: () -> Boolean,
    ): List<String> = withOpenQueue {
        if (!isCurrent() || revision != advertisingRevision.get()) return@withOpenQueue emptyList()
        if (limited) {
            val users = (listOf(appUserId) + queueStore.advertisingUsers).distinct()
            queueStore.enqueueAdRevocations(users)
            users
        } else {
            val pending = queueStore.load(appUserId) ?: AppActorQueuedAttributeMutation()
            val key = AppActorAttributeReservedKeys.limitAdTracking
            val updated = pending.copy(
                attributes = pending.attributes + (key to JsonPrimitive("false")),
                unsetAttributes = pending.unsetAttributes - key,
            )
            queueStore.save(appUserId, updated.takeBounded())
            listOf(appUserId)
        }
    }.orEmpty()

    private suspend fun flushRevocations(users: List<String>) {
        // Never take another user's flush lock while holding one.
        users.forEach { user ->
            try {
                flushMutex(user).withLock { flushLocked(user, FlushPass.Revocations) }
            } catch (error: Exception) {
                throwIfCancellation(error)
                AppActorLogger.debug("Advertising preference delivery deferred.")
            }
        }
    }

    private fun rememberAdvertisingUser(user: String) {
        // A timeout is ambiguous. Keep only owner IDs, with no eviction on an
        // unconfirmed attempt. Remove an owner on fold or confirmed cleanup.
        queueStore.advertisingUsers = (queueStore.advertisingUsers - user) + user
    }

    // Never persist an advertising ID for replay after the user has opted out.
    private suspend fun sendAdvertisingId(
        appUserId: String,
        type: String,
        value: String,
        revision: Long,
        isCurrent: () -> Boolean,
    ) {
        fun current() = isCurrent() && revision == advertisingRevision.get()
        var revokedUsers = emptyList<String>()
        flushMutex(appUserId).withLock {
            if (!isCurrent() || !flushLocked(appUserId) || !current()) return
            // This also gates manually supplied values. Unknown permission never authorizes a send.
            val fresh = readPlayId(advertisingIdProvider) ?: return
            if (fresh.limitAdTracking) {
                revokedUsers = queueAdvertisingPreference(appUserId, true, revision, isCurrent)
                return@withLock
            }
            // Rotation or a different provider invalidates this value, not the user's permission.
            if (fresh.type.wireValue != type || !fresh.id.equals(value, ignoreCase = true)) return
            // A lost response may have reached the server. Record the owner before dispatch
            // so a concurrent account change or opt-out will also clean that account.
            withOpenQueue {
                if (!current()) return
                rememberAdvertisingUser(appUserId)
            } ?: return
            if (!current()) return
            try {
                postIdentifier(appUserId, type, value)
            } catch (error: Exception) {
                throwIfCancellation(error)
                val failure = error.toAppActorError(defaultMessage = "Advertising ID delivery failed.")
                if (!failure.isTransient) throw failure
                // No retry of this body. Catch a revocation during the failed attempt, too.
                if (current() && readPlayId(advertisingIdProvider)?.limitAdTracking == true) {
                    revokedUsers = queueAdvertisingPreference(appUserId, true, revision, isCurrent)
                }
            }
        }
        flushRevocations(revokedUsers)
    }

    private fun AppActorQueuedAttributeMutation.withIdentifiers(ids: Map<String, String>) = copy(
        integrationIdentifiers = integrationIdentifiers + ids,
        unsetIntegrationIdentifiers = unsetIntegrationIdentifiers - ids.keys,
    )

    suspend fun collectAttributionFromUrl(appUserId: String, fields: Map<String, String>) {
        if (fields.isEmpty()) return
        enqueueAttributionRequest(
            appUserId, AttributionUrl.attribution(fields).toRequestDTO(), AttributionUrl.identifiers(fields),
        )
    }

    private fun buildAutomaticProfileContextAttributes(): Map<String, AppActorAttributeValue> {
        val attributes = buildMap<String, AppActorAttributeValue> {
            putProfileString(AppActorAttributeReservedKeys.bundleId, packageName, MAX_BUNDLE_ID_LENGTH)
            putProfileString(
                AppActorAttributeReservedKeys.locale,
                Locale.getDefault().toLanguageTag(),
                MAX_LOCALE_LENGTH,
            )
            putProfileString(AppActorAttributeReservedKeys.timezone, TimeZone.getDefault().id, MAX_TIMEZONE_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.platform, "android", MAX_PLATFORM_LENGTH)
            platformInfoProvider()?.let { platformInfo ->
                putProfileString(
                    AppActorAttributeReservedKeys.platformFlavor,
                    platformInfo.flavor,
                    MAX_PLATFORM_INFO_LENGTH,
                )
                putProfileString(
                    AppActorAttributeReservedKeys.platformVersion,
                    platformInfo.version,
                    MAX_PLATFORM_INFO_LENGTH,
                )
            }
            putProfileString(AppActorAttributeReservedKeys.appBuild, appBuildProvider(), MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.manufacturer, Build.MANUFACTURER, MAX_DEVICE_MODEL_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osBuild, Build.ID, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osApiLevel, Build.VERSION.SDK_INT.toString(), 16)
            putProfileString(AppActorAttributeReservedKeys.deviceModel, Build.MODEL, MAX_DEVICE_MODEL_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.osVersion, Build.VERSION.RELEASE, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.sdkVersion, AppActorSDK.version, MAX_VERSION_LENGTH)
            putProfileString(AppActorAttributeReservedKeys.appVersion, appVersionProvider(), MAX_VERSION_LENGTH)
            normalizeAlpha2Country(countryProvider())?.let {
                put(AppActorAttributeReservedKeys.localeCountry, AppActorAttributeValue.string(it))
            }
        }
        return attributes
    }

    /**
     * Stable fingerprint of an automatic device-attribute bucket. Deterministic across
     * launches (sorted-key canonical form + SHA-256), used to skip the redundant
     * per-launch attribute write when the device context hasn't changed.
     */
    private fun profileContextFingerprint(normalized: Map<String, JsonElement?>): String {
        val canonical = normalized.entries
            .sortedBy { it.key }
            .joinToString("\n") { (key, value) -> "$key=${value?.toString() ?: "\u0000"}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun MutableMap<String, AppActorAttributeValue>.putProfileString(
        key: String,
        raw: String?,
        maxLength: Int,
    ) {
        val normalized = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= maxLength } ?: return
        put(key, AppActorAttributeValue.string(normalized))
    }

    suspend fun updateAttribution(
        appUserId: String,
        attribution: AppActorAttribution,
    ) {
        enqueueAttributionRequest(appUserId, attribution.toRequestDTO(), attribution.identifiers)
    }

    suspend fun enqueueAttributionRequest(
        appUserId: String,
        request: AppActorAttributionRequestDTO,
        integrationIds: Map<String, String> = emptyMap(),
    ) {
        // Attribution writes do not update identifiers on the server. Route only
        // validated non-ad values through the regular identifier queue.
        val ids = buildMap {
            (request.identifiers + integrationIds).forEach { (raw, value) ->
                val type = AppActorAttributesValidation.normalizeIntegrationIdentifierType(raw)
                if (AppActorAttributesValidation.isSafeAttributionKey(type)) {
                    AppActorAttributesValidation.validateIntegrationIdentifierValue(value)
                    put(type, value)
                }
            }
        }
        val attribution = request.copy(
            identifiers = emptyMap(),
            metadata = request.metadata.filterKeys(AppActorAttributesValidation::isSafeAttributionKey),
        )
        withOpenQueue {
            val existing = queueStore.load(appUserId) ?: AppActorQueuedAttributeMutation()
            val updated = existing.withIdentifiers(ids).copy(attribution = attribution).takeBounded()
            queueStore.save(appUserId, updated)
            val deliveredUsers = queueStore.loadDeliveredAttributionUserIds()
            if (appUserId in deliveredUsers) {
                queueStore.saveDeliveredAttributionUserIds(deliveredUsers - appUserId)
            }
        }
        flushPending(appUserId)
    }

    /**
     * Moves queued attribute mutations and any delivered-attribution marker from [fromAppUserId]
     * to [toAppUserId] when an anonymous user folds into a logged-in user, clearing any stale
     * queued attribution on [toAppUserId] when [fromAppUserId] already sent or queued a newer one.
     */
    suspend fun moveQueuedMutations(
        fromAppUserId: String,
        toAppUserId: String,
    ) {
        if (fromAppUserId == toAppUserId) return
        withOpenQueue {
            val owners = queueStore.advertisingUsers
            if (fromAppUserId in owners) {
                queueStore.advertisingUsers = (owners - fromAppUserId - toAppUserId) + toAppUserId
            }
            val moved = queueStore.load(fromAppUserId)
            val deliveredUsers = queueStore.loadDeliveredAttributionUserIds()
            val wasDelivered = fromAppUserId in deliveredUsers
            if (moved == null && !wasDelivered) return@withOpenQueue

            val target = queueStore.load(toAppUserId)
            val nextAttributes = if (moved != null) {
                ((target?.attributes ?: emptyMap()) - moved.unsetAttributes.toSet()) + moved.attributes
            } else {
                target?.attributes ?: emptyMap()
            }
            val nextUnsetAttributes = if (moved != null) {
                (((target?.unsetAttributes ?: emptyList()) - moved.attributes.keys) + moved.unsetAttributes)
                    .distinct()
            } else {
                target?.unsetAttributes ?: emptyList()
            }
            val nextIntegrationIds = if (moved != null) {
                ((target?.integrationIdentifiers ?: emptyMap()) - moved.unsetIntegrationIdentifiers.toSet()) +
                    moved.integrationIdentifiers
            } else {
                target?.integrationIdentifiers ?: emptyMap()
            }
            val nextUnsetIntegrationIds = if (moved != null) {
                (((target?.unsetIntegrationIdentifiers ?: emptyList()) - moved.integrationIdentifiers.keys) +
                    moved.unsetIntegrationIdentifiers).distinct()
            } else {
                target?.unsetIntegrationIdentifiers ?: emptyList()
            }
            val nextAttribution = when {
                moved?.attribution != null -> moved.attribution
                wasDelivered -> null
                else -> target?.attribution
            }
            val merged = AppActorQueuedAttributeMutation(
                attributes = nextAttributes,
                unsetAttributes = nextUnsetAttributes,
                integrationIdentifiers = nextIntegrationIds,
                unsetIntegrationIdentifiers = nextUnsetIntegrationIds,
                attribution = nextAttribution,
            ).takeBounded()

            queueStore.save(toAppUserId, merged.takeUnless { it.isEmpty() })
            queueStore.save(fromAppUserId, null)

            val anyOtherQueuedAttribution = hasAnyQueuedAttribution(excludeAppUserId = toAppUserId)
            val anyQueuedAttributionAnywhere = anyOtherQueuedAttribution || merged.attribution != null
            val nextDelivered = when {
                !anyQueuedAttributionAnywhere -> emptySet()
                moved?.attribution != null -> deliveredUsers - fromAppUserId - toAppUserId
                wasDelivered -> (deliveredUsers - fromAppUserId).let {
                    if (anyOtherQueuedAttribution) it + toAppUserId else emptySet()
                }
                else -> deliveredUsers - fromAppUserId
            }
            if (nextDelivered != deliveredUsers) {
                queueStore.saveDeliveredAttributionUserIds(nextDelivered)
            }
        }
    }

    /**
     * Flushes queued mutations for [appUserId]. Whatever was delivered or dropped leaves the queue
     * when the flush ends, even when a later step failed.
     *
     * A mutation the server rejects for good (400, 409, 413, 422) is logged and dropped, so one
     * bad value can't hold back everything queued behind it or fail every later write, logIn and
     * logOut. The server rejects a whole PATCH for one bad key, so a rejected PATCH is split in
     * halves until the bad keys are isolated.
     *
     * @param waitForRunningFlush `false` returns `false` at once when a flush of this user is
     *   already running, instead of waiting behind it (a 429 backoff can take minutes). That flush
     *   sends the queue, and whatever it misses stays queued.
     * @return `true` when nothing is left to send (everything was delivered or dropped), `false`
     *   when mutations stay queued for a later flush. Throws on any other permanent failure, such
     *   as an invalid API key.
     */
    suspend fun flushPending(
        appUserId: String,
        waitForRunningFlush: Boolean = true,
    ): Boolean {
        val mutex = flushMutex(appUserId)
        if (waitForRunningFlush) {
            mutex.lock()
        } else if (!mutex.tryLock()) {
            return false
        }
        try {
            return flushLocked(appUserId)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun postIdentifier(appUserId: String, type: String, value: String) {
        deliver {
            backendClient.postIntegrationIdentifier(
                appUserId = appUserId,
                request = AppActorIntegrationIdentifierRequestDTO(
                    type = type,
                    value = value,
                    sdkVersion = AppActorSDK.version,
                    observedAt = AppActorIso8601.format(java.util.Date()),
                ),
            )
        }
    }

    private enum class FlushPass { Revocations, Consent, All }

    private suspend fun flushLocked(appUserId: String, pass: FlushPass = FlushPass.All): Boolean {
        // A manager from before a reset() must not send what the next session queued.
        val queued = withOpenQueue { queueStore.load(appUserId) } ?: return true
        if (queued.isEmpty()) {
            queueMutex.withLock { queueStore.save(appUserId, null) }
            return true
        }

        val pending = when (pass) {
            FlushPass.Revocations -> {
                if (!queued.revokesAdvertising) return true
                AppActorQueuedAttributeMutation().revokingAdvertising()
            }
            FlushPass.Consent -> queued.privacyOnly()
            FlushPass.All -> queued
        }
        // What was delivered or dropped so far, removed from the queue in one write at the end.
        var flushed = AppActorQueuedAttributeMutation()
        var attributionDelivered = false
        return try {
            val lat = AppActorAttributeReservedKeys.limitAdTracking
            if (pending.revokesAdvertising) {
                // Treat the flag and both idempotent deletes as one durable operation.
                // Partial failures must not forget an owner or strand just one deletion.
                val preference = mapOf(lat to JsonPrimitive("true"))
                patchAttributes(appUserId, preference)
                AD_TYPES.forEach { deleteIdentifier(appUserId, it) }
                flushed = flushed.copy(attributes = preference, unsetIntegrationIdentifiers = AD_TYPES)
            }
            val attributes = pending.attributes - flushed.attributes.keys
            // A slow custom mutation must not consume the pre-receipt timeout first.
            for (consent in listOf(true, false)) {
                val batch = attributes.filterKeys { (it in CONSENT_KEYS) == consent }
                if (batch.isNotEmpty()) {
                    patchIsolatingRejections(appUserId, batch) { done ->
                        flushed = flushed.copy(attributes = flushed.attributes + done)
                    }
                }
                pending.unsetAttributes.filter { (it in CONSENT_KEYS) == consent }.forEach { key ->
                    deliver {
                        try {
                            backendClient.deleteUserAttribute(appUserId = appUserId, key = key)
                        } catch (throwable: AppActorBackendException.Http) {
                            if (throwable.statusCode != 404 || !throwable.signatureVerified) throw throwable
                        }
                    }
                    flushed = flushed.copy(unsetAttributes = flushed.unsetAttributes + key)
                }
            }
            suspend fun deliverDeletion(type: String) {
                deliver { deleteIdentifier(appUserId, type) }
                flushed = flushed.copy(unsetIntegrationIdentifiers = flushed.unsetIntegrationIdentifiers + type)
            }
            val deletes = pending.unsetIntegrationIdentifiers - flushed.unsetIntegrationIdentifiers.toSet()
            val (adDeletes, otherDeletes) = deletes.partition(::isAdvertisingId)
            adDeletes.forEach { deliverDeletion(it) }
            pending.integrationIdentifiers.forEach { (type, value) ->
                // Older SDKs could persist manually supplied ad IDs. Do not replay them.
                if (!isAdvertisingId(type)) postIdentifier(appUserId, type, value)
                flushed = flushed.copy(integrationIdentifiers = flushed.integrationIdentifiers + (type to value))
            }
            otherDeletes.forEach { deliverDeletion(it) }
            pending.attribution?.let { request ->
                attributionDelivered = deliver { backendClient.postAttribution(appUserId, request.clippedToServerLimits()) }
                flushed = flushed.copy(attribution = request)
            }
            true
        } catch (throwable: Throwable) {
            if (throwable is VirtualMachineError) throw throwable
            throwIfCancellation(throwable)
            val error = throwable.toAppActorError(defaultMessage = "Attribute flush failed.")
            val http = throwable.httpFailure
            val unverifiedRejection = http != null && !http.signatureVerified &&
                (http.statusCode in REJECTED_PAYLOAD_STATUS_CODES || http.statusCode == 404)
            if (!error.isTransient && !unverifiedRejection) throw error
            AppActorLogger.debug("Attribute flush failed; pending mutations remain queued.")
            false
        } finally {
            withContext(NonCancellable) {
                removeFlushed(appUserId, flushed, attributionDelivered)
            }
        }
    }

    private fun flushMutex(appUserId: String): Mutex =
        synchronized(flushMutexes) { flushMutexes.getOrPut(appUserId) { Mutex() } }

    private suspend fun deleteIdentifier(appUserId: String, type: String) {
        try {
            backendClient.deleteIntegrationIdentifier(appUserId = appUserId, type = type)
        } catch (error: AppActorBackendException.Http) {
            if (error.statusCode != 404 || !error.signatureVerified) throw error
        }
    }

    private suspend fun patchAttributes(appUserId: String, attributes: Map<String, JsonElement>) {
        backendClient.patchUserAttributes(
            appUserId = appUserId,
            request = AppActorAttributesPatchRequestDTO(
                attributes = attributes,
                sdkVersion = AppActorSDK.version,
                observedAt = AppActorIso8601.format(java.util.Date()),
            ),
        )
    }

    /** Sends one request. Returns `false` when the server rejected its payload for good. */
    private suspend fun deliver(send: suspend () -> Unit): Boolean {
        // A 409 for a replayed signing nonce never gets here: the backend client sends the
        // request again with a fresh nonce.
        val rejection = rejectionOf(send) ?: return true
        AppActorLogger.warn("Customer attribute mutation rejected by the server; dropping it: ${rejection.message}")
        return false
    }

    /** Sends one request. Returns the failure if the server rejected its payload for good. */
    private suspend fun rejectionOf(send: suspend () -> Unit): Throwable? {
        return try {
            send()
            null
        } catch (throwable: Throwable) {
            if (!throwable.isRejectedPayload) throw throwable
            throwable
        }
    }

    /**
     * PATCHes [attributes] and reports them to [onDone] once delivered or dropped. If the server
     * rejects them, the keys are split in halves and each half is sent again, so a single bad key
     * among n costs about 2*log2(n) requests and only the keys the server rejects on their own
     * are dropped.
     */
    private suspend fun patchIsolatingRejections(
        appUserId: String,
        attributes: Map<String, JsonElement>,
        onDone: (Map<String, JsonElement>) -> Unit,
    ) {
        val send: suspend () -> Unit = { patchAttributes(appUserId, attributes) }
        if (attributes.size == 1) {
            deliver(send)
        } else if (rejectionOf(send) != null) {
            val keys = attributes.keys.sorted()
            keys.chunked((keys.size + 1) / 2).forEach { half ->
                patchIsolatingRejections(appUserId, attributes.filterKeys { it in half }, onDone)
            }
            return
        }
        onDone(attributes)
    }

    private suspend fun removeFlushed(
        appUserId: String,
        flushed: AppActorQueuedAttributeMutation,
        attributionDelivered: Boolean,
    ) {
        if (flushed.isEmpty()) return
        withOpenQueue {
            val remaining = queueStore.load(appUserId)?.removeFlushed(flushed)
            queueStore.save(appUserId, remaining)

            if (flushed.revokesAdvertising) {
                queueStore.advertisingUsers = queueStore.advertisingUsers - appUserId
            }
            if (flushed.attribution == null) return@withOpenQueue
            val currentDelivered = queueStore.loadDeliveredAttributionUserIds()
            val anyOtherQueuedAttribution = hasAnyQueuedAttribution(excludeAppUserId = appUserId)
            val anyQueuedAttributionAnywhere = anyOtherQueuedAttribution || remaining?.attribution != null
            val nextDelivered = when {
                !anyQueuedAttributionAnywhere -> emptySet()
                attributionDelivered && anyOtherQueuedAttribution -> currentDelivered + appUserId
                else -> currentDelivered
            }
            if (nextDelivered != currentDelivered) {
                queueStore.saveDeliveredAttributionUserIds(nextDelivered)
            }
        }
    }

    private fun hasAnyQueuedAttribution(excludeAppUserId: String? = null): Boolean =
        queueStore.pendingAppUserIds().any { id ->
            id != excludeAppUserId && queueStore.load(id)?.attribution != null
        }

    /**
     * Flushes every user's queue. One user's failure doesn't hold back the others, and the first
     * one is rethrown once all were tried. An auth failure (401, 403) would fail every user alike,
     * so it is rethrown at once.
     */
    suspend fun flushPendingForAllUsers() {
        var firstFailure: Throwable? = null
        // A slow custom write for a mixed bucket must not block another user's consent.
        val users = withOpenQueue {
            queueStore.pendingAppUserIds().associateWith { queueStore.load(it) }
        } ?: return
        val failed = mutableSetOf<String>()
        suspend fun runPass(ids: Iterable<String>, pass: FlushPass) {
            for (id in ids) {
                if (id in failed) continue
                try {
                    val completed = flushMutex(id).withLock { flushLocked(id, pass) }
                    if (!completed) failed += id
                } catch (throwable: Throwable) {
                    throwIfCancellation(throwable)
                    if (throwable.httpFailure?.statusCode in AUTH_FAILURE_STATUS_CODES) throw throwable
                    failed += id
                    if (firstFailure == null) firstFailure = throwable
                }
            }
        }

        val revocations = users.filterValues { it?.revokesAdvertising == true }.keys
        val consent = users.filterValues { it?.hasConsent == true }.keys
        runPass(revocations, FlushPass.Revocations)
        runPass(consent, FlushPass.Consent)
        runPass(consent + users.keys, FlushPass.All)
        firstFailure?.let { throw it }
    }

    /** Runs [block] under the queue lock, unless reset() cleared this manager: then it does nothing. */
    private suspend inline fun <T> withOpenQueue(block: () -> T): T? =
        queueMutex.withLock { if (isCleared) null else block() }

    suspend fun clearQueue() {
        queueMutex.withLock {
            isCleared = true
            queueStore.clearAll()
        }
    }

    private suspend fun enqueue(
        appUserId: String,
        transform: (AppActorQueuedAttributeMutation) -> AppActorQueuedAttributeMutation,
    ) {
        withOpenQueue {
            val existing = queueStore.load(appUserId) ?: AppActorQueuedAttributeMutation()
            queueStore.save(appUserId, transform(existing).takeBounded())
        }
    }

    private suspend fun enqueueNormalizedAttributes(
        appUserId: String,
        normalized: Map<String, JsonElement?>,
    ) {
        enqueue(appUserId) { existing ->
            val nextAttributes = existing.attributes.toMutableMap()
            val nextUnset = existing.unsetAttributes.toMutableSet()
            normalized.forEach { (key, value) ->
                if (value == null) {
                    nextAttributes.remove(key)
                    nextUnset += key
                } else {
                    nextAttributes[key] = value
                    nextUnset -= key
                }
            }
            existing.copy(
                attributes = nextAttributes,
                unsetAttributes = nextUnset.toList(),
            )
        }
    }

    private suspend fun dropQueuedAttributeValues(
        appUserId: String,
        attributes: Map<String, JsonElement>,
    ) {
        if (attributes.isEmpty()) return
        withOpenQueue {
            val current = queueStore.load(appUserId) ?: return@withOpenQueue
            queueStore.save(
                appUserId,
                current.copy(
                    attributes = current.attributes.filterNot { (key, value) ->
                        attributes[key] == value
                    },
                ),
            )
        }
    }

    private fun normalizeAttributes(
        attributes: Map<String, AppActorAttributeValue?>,
        allowReservedKeys: Boolean,
    ): Map<String, kotlinx.serialization.json.JsonElement?> {
        return attributes.filterKeys { !isAdvertisingId(it) }.mapKeys { (key, _) ->
            if (allowReservedKeys) {
                AppActorAttributesValidation.normalizeReservedKey(key)
            } else {
                AppActorAttributesValidation.normalizeCustomKey(key)
            }
        }.mapValues { (_, value) ->
            value?.also(AppActorAttributesValidation::validateValue)?.toAttributePatchElement()
        }
    }

    private fun AppActorAttribution.toRequestDTO(): AppActorAttributionRequestDTO {
        return AppActorAttributionRequestDTO(
            provider = provider.trim(),
            status = status?.trim()?.takeIf { it.isNotEmpty() },
            providerName = providerName?.trim()?.takeIf { it.isNotEmpty() },
            campaignId = campaignId?.trim()?.takeIf { it.isNotEmpty() },
            campaignName = campaignName?.trim()?.takeIf { it.isNotEmpty() },
            adGroupId = adGroupId?.trim()?.takeIf { it.isNotEmpty() },
            adGroupName = adGroupName?.trim()?.takeIf { it.isNotEmpty() },
            adId = adId?.trim()?.takeIf { it.isNotEmpty() },
            adName = adName?.trim()?.takeIf { it.isNotEmpty() },
            creativeId = creativeId?.trim()?.takeIf { it.isNotEmpty() },
            creativeName = creativeName?.trim()?.takeIf { it.isNotEmpty() },
            keywordId = keywordId?.trim()?.takeIf { it.isNotEmpty() },
            network = network?.trim()?.takeIf { it.isNotEmpty() },
            campaign = campaign?.trim()?.takeIf { it.isNotEmpty() } ?: campaignName?.trim()?.takeIf { it.isNotEmpty() },
            adGroup = adGroup?.trim()?.takeIf { it.isNotEmpty() } ?: adGroupName?.trim()?.takeIf { it.isNotEmpty() },
            ad = ad?.trim()?.takeIf { it.isNotEmpty() } ?: adName?.trim()?.takeIf { it.isNotEmpty() },
            creative = creative?.trim()?.takeIf { it.isNotEmpty() } ?: creativeName?.trim()?.takeIf { it.isNotEmpty() },
            keyword = keyword?.trim()?.takeIf { it.isNotEmpty() },
            source = source?.trim()?.takeIf { it.isNotEmpty() },
            medium = medium?.trim()?.takeIf { it.isNotEmpty() },
            clickId = clickId?.trim()?.takeIf { it.isNotEmpty() },
            metadata = metadata.mapKeys { (key, _) ->
                AppActorAttributesValidation.normalizeCustomKey(key)
            }.mapValues { (_, value) ->
                AppActorAttributesValidation.validateValue(value)
                value.toJsonElement()
            },
            attributedAt = attributedAt?.let(AppActorIso8601::format),
            observedAt = observedAt?.let(AppActorIso8601::format),
            sdkVersion = AppActorSDK.version,
        )
    }

    private fun AppActorQueuedAttributeMutation.takeBounded(): AppActorQueuedAttributeMutation {
        return copy(
            attributes = attributes.preserveConsentValues(),
            unsetAttributes = unsetAttributes.distinct().preserveConsentDeletes(),
            integrationIdentifiers = integrationIdentifiers.takeLastBounded(MAX_PENDING_INTEGRATION_IDENTIFIERS),
            unsetIntegrationIdentifiers = unsetIntegrationIdentifiers.distinct().preserveAdDeletes(),
            attribution = attribution,
        )
    }

    private fun AppActorQueuedAttributeMutation.removeFlushed(
        flushed: AppActorQueuedAttributeMutation,
    ): AppActorQueuedAttributeMutation =
        copy(
            attributes = attributes.filterNot { (key, value) -> flushed.attributes[key] == value },
            unsetAttributes = unsetAttributes.filterNot { key -> key in flushed.unsetAttributes },
            integrationIdentifiers = integrationIdentifiers.filterNot { (type, value) ->
                flushed.integrationIdentifiers[type] == value
            },
            unsetIntegrationIdentifiers = unsetIntegrationIdentifiers.filterNot { type ->
                // An older standalone DELETE cannot acknowledge part of a later LAT revocation.
                type in flushed.unsetIntegrationIdentifiers &&
                    !(revokesAdvertising && !flushed.revokesAdvertising && type in AD_TYPES)
            },
            attribution = attribution.takeUnless { attribution == flushed.attribution },
        ).takeBounded()

    private fun Map<String, JsonElement>.preserveConsentValues(): Map<String, JsonElement> {
        if (size <= MAX_PENDING_ATTRIBUTES) return this
        val consent = filterKeys { it in CONSENT_KEYS }
        return (this - CONSENT_KEYS).takeLastBounded(MAX_PENDING_ATTRIBUTES - consent.size) + consent
    }

    private fun List<String>.preserveConsentDeletes(): List<String> {
        if (size <= MAX_PENDING_ATTRIBUTES) return this
        val (consent, other) = partition { it in CONSENT_KEYS }
        return consent + other.takeLast(MAX_PENDING_ATTRIBUTES - consent.size)
    }

    private fun List<String>.preserveAdDeletes(): List<String> {
        if (size <= MAX_PENDING_INTEGRATION_IDENTIFIERS) return this
        val (ads, other) = partition(::isAdvertisingId)
        return ads + other.takeLast(MAX_PENDING_INTEGRATION_IDENTIFIERS - ads.size)
    }

    private fun <K, V> Map<K, V>.takeLastBounded(max: Int): Map<K, V> {
        if (size <= max) return this
        return entries.toList().takeLast(max).associate { it.key to it.value }
    }

    private val Throwable.isRejectedPayload: Boolean
        get() {
            val http = httpFailure ?: return false
            return http.signatureVerified && !http.isConcurrentMerge && http.statusCode in REJECTED_PAYLOAD_STATUS_CODES
        }

    /** The HTTP status behind this failure, also when flushPending wrapped it in an AppActorError. */
    private val Throwable.httpFailure: AppActorBackendException.Http?
        get() = ((this as? AppActorError)?.cause ?: this) as? AppActorBackendException.Http

    private companion object {
        /** Statuses with which the server rejects a payload for good; resending can't succeed. */
        val REJECTED_PAYLOAD_STATUS_CODES = setOf(400, 409, 413, 422)
        val AUTH_FAILURE_STATUS_CODES = setOf(401, 403)
        const val MAX_PENDING_ATTRIBUTES = 100
        const val MAX_PENDING_INTEGRATION_IDENTIFIERS = 50
        private const val MAX_PLATFORM_LENGTH = 24
        private const val MAX_PLATFORM_INFO_LENGTH = 50
        private const val MAX_VERSION_LENGTH = 64
        private const val MAX_DEVICE_MODEL_LENGTH = 120
        private const val MAX_BUNDLE_ID_LENGTH = 255
        private const val MAX_LOCALE_LENGTH = 32
        private const val MAX_TIMEZONE_LENGTH = 80
    }
}

private val ALPHA_2_COUNTRY = Regex("^[A-Z]{2}$")

/**
 * The ISO 3166-1 alpha-2 code in [raw], or null. Locale can report a UN M.49 region such as
 * "419", which the backend rejects.
 */
internal fun normalizeAlpha2Country(raw: String?): String? {
    val normalized = raw?.trim()?.uppercase(Locale.US).orEmpty()
    return normalized.takeIf { ALPHA_2_COUNTRY.matches(it) }
}
