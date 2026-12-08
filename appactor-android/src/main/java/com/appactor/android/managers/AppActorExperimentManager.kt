package com.appactor.android.managers

import android.content.Context
import android.content.SharedPreferences
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorExperimentAssignmentResponseDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentTargetDTO
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorConfigValueType
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorExperimentAssignment
import com.appactor.android.models.AppActorExperimentTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class AppActorExperimentManager(
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorExperimentCacheStore,
    private val appVersionProvider: () -> String?,
    private val countryProvider: () -> String?,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
    context: Context? = null,
) {

    private val stateLock = ReentrantLock()
    private val cachedAssignments = linkedMapOf<String, CachedAssignment>()
    // Keyed by user too: a user adopted by restore or sync must not join the previous user's fetch.
    private val inFlight = linkedMapOf<Pair<String, String>, CompletableDeferred<AppActorExperimentAssignment?>>()
    private val batchInFlight = linkedMapOf<String, CompletableDeferred<Map<String, AppActorExperimentAssignment>>>()

    private val exposureLock = Any()
    private val inFlightExposures = hashSetOf<String>()
    private val reportedExposures = hashSetOf<String>()
    private val exposurePrefs: SharedPreferences? = context?.applicationContext
        ?.getSharedPreferences(EXPOSURE_PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var lastRequestId: String? = null

    @Volatile
    private var cacheGeneration: Long = 0

    @Volatile
    private var lastCacheUserId: String? = null

    @Volatile
    private var lastBatchEvaluatedAtMillis: Long? = null

    init {
        exposurePrefs?.getStringSet(EXPOSURE_KEYS_PREF, null)?.let { saved ->
            synchronized(exposureLock) {
                reportedExposures.addAll(saved)
            }
        }
    }

    suspend fun refresh(appUserId: String): Map<String, AppActorExperimentAssignment> {
        val deferred = stateLock.withLock {
            batchInFlight[appUserId] ?: startBatchEvaluateLocked(appUserId)
        }
        return deferred.await()
    }

    suspend fun getAssignment(
        experimentKey: String,
        appUserId: String,
        autoReportExposure: Boolean = true,
    ): AppActorExperimentAssignment? {
        if (experimentKey.isBlank()) {
            throw AppActorError.InvalidConfiguration("experimentKey must not be blank.")
        }
        val cachedHit = stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            val entry = cachedAssignments[experimentKey]
            val batchFresh = lastBatchEvaluatedAtMillis?.let(::isFresh) == true
            when {
                entry != null && isFresh(entry.cachedAtMillis) -> true to entry.assignment?.toPublic()
                batchFresh -> true to null
                else -> false to null
            }
        }
        if (cachedHit.first) {
            cachedHit.second?.let { assignment ->
                if (autoReportExposure) {
                    maybeAutoReportExposure(appUserId, assignment)
                }
            }
            return cachedHit.second
        }

        val resolved = try {
            val evaluated = refresh(appUserId)
            evaluated[experimentKey]
        } catch (unsupported: UnsupportedOperationException) {
            // Only fallback if a backend client test stub omitted postExperimentsEvaluate.
            fetchSingleLegacyFallback(experimentKey, appUserId)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to evaluate experiments.")
            }
            stateLock.withLock {
                useAssignmentsOfLocked(appUserId)
                cachedAssignments[experimentKey]?.assignment?.toPublic()
            } ?: throw throwable.toAppActorError("Failed to evaluate experiments.")
        }

        if (resolved != null && autoReportExposure) {
            maybeAutoReportExposure(appUserId, resolved)
        }
        return resolved
    }

    fun cached(
        experimentKey: String,
        appUserId: String? = null,
    ): AppActorExperimentAssignment? {
        if (experimentKey.isBlank()) return null
        return stateLock.withLock {
            if (appUserId != null) {
                useAssignmentsOfLocked(appUserId)
            }
            cachedAssignments[experimentKey]?.assignment?.toPublic()
        }
    }

    fun activeOfferingOverrideId(appUserId: String?): String? {
        if (appUserId.isNullOrBlank()) return null
        return stateLock.withLock {
            activeOfferingOverrideAssignmentLocked(appUserId)
                ?.let { (it.target as? AppActorExperimentTarget.Offering)?.offeringId }
        }
    }

    suspend fun refreshIfNeededForOfferingOverride(
        appUserId: String?,
        forceRefresh: Boolean = false,
    ) {
        if (appUserId.isNullOrBlank()) return
        val needsRefresh = forceRefresh || stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            lastBatchEvaluatedAtMillis?.let(::isFresh) != true
        }
        if (!needsRefresh) return
        try {
            refresh(appUserId)
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.debug("Offering override experiment refresh skipped: ${throwable.message}")
        }
    }

    fun reportOfferingOverrideExposureIfNeeded(
        appUserId: String?,
        offeringId: String,
    ) {
        if (appUserId.isNullOrBlank() || offeringId.isBlank()) return
        val assignment = stateLock.withLock {
            useAssignmentsOfLocked(appUserId)
            cachedAssignments.values
                .asSequence()
                .mapNotNull { it.assignment }
                .filter { !it.isHoldout }
                .map { it.toPublic() }
                .firstOrNull { candidate ->
                    (candidate.target as? AppActorExperimentTarget.Offering)?.offeringId == offeringId
                }
        } ?: return
        maybeAutoReportExposure(appUserId, assignment)
    }

    suspend fun logExposure(
        experimentKey: String,
        appUserId: String,
    ) {
        if (experimentKey.isBlank()) {
            throw AppActorError.InvalidConfiguration("experimentKey must not be blank.")
        }
        val assignment = cached(experimentKey, appUserId)
            ?: getAssignment(experimentKey, appUserId, autoReportExposure = false)
            ?: return
        if (!isReportableExplicitExposure(assignment)) return
        sendExposureOnce(appUserId, assignment)
    }

    private fun activeOfferingOverrideAssignmentLocked(appUserId: String): AppActorExperimentAssignment? {
        useAssignmentsOfLocked(appUserId)
        return cachedAssignments.values
            .asSequence()
            .mapNotNull { it.assignment }
            .filter { !it.isHoldout }
            .map { it.toPublic() }
            .firstOrNull { it.target is AppActorExperimentTarget.Offering }
    }

    fun requestId(): String? = lastRequestId

    fun clearCache(appUserId: String? = null) {
        val (cancelledSingle, cancelledBatch) = stateLock.withLock {
            cacheGeneration += 1
            val currentSingle = inFlight.values.toList()
            val currentBatch = batchInFlight.values.toList()
            cachedAssignments.clear()
            inFlight.clear()
            batchInFlight.clear()
            lastRequestId = null
            lastCacheUserId = null
            lastBatchEvaluatedAtMillis = null
            currentSingle to currentBatch
        }
        cancelledSingle.forEach { it.cancel(CancellationException("Experiment cache cleared.")) }
        cancelledBatch.forEach { it.cancel(CancellationException("Experiment cache cleared.")) }
        appUserId?.let { userId ->
            cacheStore.clear(userId)
            synchronized(exposureLock) {
                reportedExposures.removeAll { it.startsWith("$userId|") }
                inFlightExposures.removeAll { it.startsWith("$userId|") }
                persistReportedExposuresLocked()
            }
        } ?: synchronized(exposureLock) {
            reportedExposures.clear()
            inFlightExposures.clear()
            exposurePrefs?.edit()?.clear()?.apply()
        }
    }

    private fun startBatchEvaluateLocked(
        appUserId: String,
    ): CompletableDeferred<Map<String, AppActorExperimentAssignment>> {
        val generation = cacheGeneration
        return CompletableDeferred<Map<String, AppActorExperimentAssignment>>().also { request ->
            batchInFlight[appUserId] = request
            backgroundScope.launchSharedRequest(
                request = request,
                cleanup = {
                    stateLock.withLock {
                        if (batchInFlight[appUserId] === request) batchInFlight.remove(appUserId)
                    }
                },
                block = { fetchBatchEvaluate(appUserId, generation) },
            )
        }
    }

    private suspend fun fetchBatchEvaluate(
        appUserId: String,
        requestGeneration: Long,
    ): Map<String, AppActorExperimentAssignment> {
        return try {
            val response = backendClient.postExperimentsEvaluate(
                appUserId = appUserId,
                appVersion = appVersionProvider(),
                country = countryProvider(),
            )
            val body = requireNotNull(response.body) { "Experiments evaluate response body was null." }
            val now = dateProviderMillis()
            val mappedEntries = body.data.assignments.mapValues { (_, dto) ->
                CachedAssignment(
                    assignment = dto.toCached(),
                    cachedAtMillis = now,
                )
            }
            persistBatchAssignments(
                entries = mappedEntries,
                evaluatedAtMillis = now,
                requestId = response.requestId ?: body.requestId,
                requestGeneration = requestGeneration,
                appUserId = appUserId,
                verified = response.signatureVerified,
            )
        } catch (unsupported: UnsupportedOperationException) {
            throw unsupported
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            if (!shouldFallbackToCache(throwable)) {
                throw throwable.toAppActorError("Failed to evaluate experiments.")
            }
            val fallback = stateLock.withLock {
                ensureGenerationLocked(requestGeneration)
                useAssignmentsOfLocked(appUserId)
                cachedAssignments.takeIf { it.isNotEmpty() || lastBatchEvaluatedAtMillis != null }
                    ?.mapValuesNotNull { it.assignment?.toPublic() }
            } ?: throw throwable.toAppActorError("Failed to evaluate experiments.")
            ensureGeneration(requestGeneration)
            fallback
        }
    }

    private suspend fun fetchSingleLegacyFallback(
        experimentKey: String,
        appUserId: String,
    ): AppActorExperimentAssignment? {
        val request = stateLock.withLock {
            inFlight[appUserId to experimentKey] ?: startSingleFetchLocked(experimentKey, appUserId)
        }
        return request.await()
    }

    private fun startSingleFetchLocked(
        experimentKey: String,
        appUserId: String,
    ): CompletableDeferred<AppActorExperimentAssignment?> {
        val generation = cacheGeneration
        val key = appUserId to experimentKey
        return CompletableDeferred<AppActorExperimentAssignment?>().also { request ->
            inFlight[key] = request
            backgroundScope.launchSharedRequest(
                request = request,
                cleanup = {
                    stateLock.withLock {
                        if (inFlight[key] === request) inFlight.remove(key)
                    }
                },
                block = {
                    try {
                        val response = backendClient.postExperimentAssignment(
                            experimentKey = experimentKey,
                            appUserId = appUserId,
                            appVersion = appVersionProvider(),
                            country = countryProvider(),
                        )
                        val body = requireNotNull(response.body) { "Experiment response body was null." }
                        val cached = CachedAssignment(
                            assignment = body.data.toCached(),
                            cachedAtMillis = dateProviderMillis(),
                        )
                        persistSingleAssignment(
                            experimentKey = experimentKey,
                            cached = cached,
                            requestId = response.requestId ?: body.requestId,
                            requestGeneration = generation,
                            appUserId = appUserId,
                            verified = response.signatureVerified,
                        )
                    } catch (throwable: Throwable) {
                        throwIfCancellation(throwable)
                        if (!shouldFallbackToCache(throwable)) {
                            throw throwable.toAppActorError("Failed to fetch experiment assignment.")
                        }
                        val fallback = stateLock.withLock {
                            ensureGenerationLocked(generation)
                            useAssignmentsOfLocked(appUserId)
                            cachedAssignments[experimentKey]
                        } ?: throw throwable.toAppActorError("Failed to fetch experiment assignment.")
                        ensureGeneration(generation)
                        fallback.assignment?.toPublic()
                    }
                },
            )
        }
    }

    private fun isReportableExplicitExposure(assignment: AppActorExperimentAssignment): Boolean =
        assignment.exposureMode == "explicit" && assignment.shouldReportExposure && !assignment.isHoldout

    private fun maybeAutoReportExposure(
        appUserId: String,
        assignment: AppActorExperimentAssignment,
    ) {
        if (!isReportableExplicitExposure(assignment)) {
            return
        }
        backgroundScope.launch {
            runCatching { sendExposureOnce(appUserId, assignment) }
                .onFailure { AppActorLogger.debug("Auto experiment exposure report failed: ${it.message}") }
        }
    }

    private suspend fun sendExposureOnce(
        appUserId: String,
        assignment: AppActorExperimentAssignment,
    ) {
        val dedupKey = "$appUserId|${assignment.experimentId}|${assignment.variantId}|${assignment.assignedAt}"
        val acquired = synchronized(exposureLock) {
            if (dedupKey in reportedExposures || dedupKey in inFlightExposures) {
                false
            } else {
                inFlightExposures.add(dedupKey)
                true
            }
        }
        if (!acquired) return
        try {
            backendClient.postExperimentExposure(
                appUserId = appUserId,
                request = AppActorExperimentExposureRequestDTO(
                    experimentId = assignment.experimentId,
                    variantId = assignment.variantId,
                ),
            )
            synchronized(exposureLock) {
                inFlightExposures.remove(dedupKey)
                reportedExposures.add(dedupKey)
                persistReportedExposuresLocked()
            }
        } catch (throwable: Throwable) {
            synchronized(exposureLock) {
                inFlightExposures.remove(dedupKey)
            }
            if (throwable is CancellationException) throw throwable
            throw throwable.toAppActorError("Failed to report experiment exposure.")
        }
    }

    private fun persistReportedExposuresLocked() {
        exposurePrefs?.edit()
            ?.putStringSet(EXPOSURE_KEYS_PREF, HashSet(reportedExposures))
            ?.apply()
    }

    private fun useAssignmentsOfLocked(appUserId: String) {
        if (lastCacheUserId == appUserId) return
        cachedAssignments.clear()
        val loaded = diskAssignments(appUserId)
        if (loaded != null) {
            cachedAssignments.putAll(loaded.entries)
            lastBatchEvaluatedAtMillis = loaded.evaluatedAtMillis
        } else {
            lastBatchEvaluatedAtMillis = null
        }
        lastCacheUserId = appUserId
    }

    private fun diskAssignments(appUserId: String): CachedAssignmentMap? {
        val cachedValue = cacheStore.load(appUserId) ?: return null
        return runCatching {
            AppActorBackendJson.instance.decodeFromString(
                CachedAssignmentMap.serializer(),
                cachedValue.payload,
            )
        }.getOrNull()
    }

    private fun persistCache(
        appUserId: String,
        evaluatedAtMillis: Long?,
        verified: Boolean,
    ) {
        val encoded = AppActorBackendJson.instance.encodeToString(
            CachedAssignmentMap.serializer(),
            CachedAssignmentMap(
                entries = cachedAssignments,
                evaluatedAtMillis = evaluatedAtMillis,
            ),
        )
        cacheStore.save(
            appUserId = appUserId,
            payload = encoded,
            verified = verified,
        )
    }

    private fun persistBatchAssignments(
        entries: Map<String, CachedAssignment>,
        evaluatedAtMillis: Long,
        requestId: String?,
        requestGeneration: Long,
        appUserId: String,
        verified: Boolean,
    ): Map<String, AppActorExperimentAssignment> {
        return stateLock.withLock {
            ensureGenerationLocked(requestGeneration)
            useAssignmentsOfLocked(appUserId)
            lastRequestId = requestId
            lastBatchEvaluatedAtMillis = evaluatedAtMillis
            cachedAssignments.clear()
            cachedAssignments.putAll(entries)
            persistCache(appUserId, evaluatedAtMillis, verified)
            ensureGenerationLocked(requestGeneration)
            entries.mapValuesNotNull { it.assignment?.toPublic() }
        }
    }

    private fun persistSingleAssignment(
        experimentKey: String,
        cached: CachedAssignment,
        requestId: String?,
        requestGeneration: Long,
        appUserId: String,
        verified: Boolean,
    ): AppActorExperimentAssignment? {
        return stateLock.withLock {
            ensureGenerationLocked(requestGeneration)
            useAssignmentsOfLocked(appUserId)
            lastRequestId = requestId
            cachedAssignments[experimentKey] = cached
            persistCache(appUserId, lastBatchEvaluatedAtMillis, verified)
            ensureGenerationLocked(requestGeneration)
            cached.assignment?.toPublic()
        }
    }

    private fun isFresh(cachedAtMillis: Long): Boolean {
        val age = dateProviderMillis() - cachedAtMillis
        return age in -MAX_CLOCK_BACKWARD_DRIFT_MILLIS until CACHE_TTL_MILLIS
    }

    private fun shouldFallbackToCache(throwable: Throwable): Boolean {
        return when (throwable) {
            is AppActorBackendException.Network -> true
            is com.appactor.android.backend.client.AppActorBackendException.Signature ->
                throwable.result == com.appactor.android.backend.client.AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange
            is AppActorBackendException.Http -> throwable.statusCode >= 500 || throwable.statusCode == 429
            is IOException -> true
            else -> false
        }
    }

    private fun ensureGeneration(expected: Long) {
        stateLock.withLock {
            ensureGenerationLocked(expected)
        }
    }

    private fun ensureGenerationLocked(expected: Long) {
        if (cacheGeneration != expected) {
            throw CancellationException("Experiment request invalidated by cache clear.")
        }
    }

    private inline fun <K, V, R : Any> Map<K, V>.mapValuesNotNull(transform: (V) -> R?): Map<K, R> {
        val out = linkedMapOf<K, R>()
        forEach { (k, v) -> transform(v)?.let { out[k] = it } }
        return out
    }

    @Serializable
    private data class CachedAssignmentMap(
        val entries: Map<String, CachedAssignment> = emptyMap(),
        val evaluatedAtMillis: Long? = null,
    )

    @Serializable
    private data class CachedAssignment(
        val assignment: CachedPublicAssignment? = null,
        val cachedAtMillis: Long,
    )

    @Serializable
    private data class CachedPublicAssignment(
        val experimentId: String,
        val experimentKey: String,
        val variantId: String,
        val variantKey: String,
        val payload: kotlinx.serialization.json.JsonElement,
        val valueType: String? = null,
        val assignedAt: String,
        val exposureMode: String? = null,
        val shouldReportExposure: Boolean = false,
        val isHoldout: Boolean = false,
        val target: CachedTarget? = null,
    ) {
        fun toPublic(): AppActorExperimentAssignment {
            return AppActorExperimentAssignment(
                experimentId = experimentId,
                experimentKey = experimentKey,
                variantId = variantId,
                variantKey = variantKey,
                payload = AppActorConfigValue(payload),
                valueType = AppActorConfigValueType.fromWireValue(valueType),
                assignedAt = assignedAt,
                exposureMode = exposureMode,
                shouldReportExposure = shouldReportExposure,
                isHoldout = isHoldout,
                target = target?.toPublic(),
            )
        }
    }

    @Serializable
    private data class CachedTarget(
        val type: String,
        val offeringId: String? = null,
        val screenRevisionId: String? = null,
        val remoteConfigValueId: String? = null,
    ) {
        fun toPublic(): AppActorExperimentTarget {
            return when (type) {
                "offering" -> offeringId?.let(AppActorExperimentTarget::Offering)
                    ?: AppActorExperimentTarget.Unknown(type)
                "screen" -> screenRevisionId?.let(AppActorExperimentTarget::Screen)
                    ?: AppActorExperimentTarget.Unknown(type)
                "remote_config" -> remoteConfigValueId?.let(AppActorExperimentTarget::RemoteConfig)
                    ?: AppActorExperimentTarget.Unknown(type)
                else -> AppActorExperimentTarget.Unknown(type)
            }
        }
    }

    private fun AppActorExperimentAssignmentResponseDTO.toCached(): CachedPublicAssignment? {
        if (!inExperiment) return null
        val experimentValue = experiment ?: return null
        val variantValue = variant ?: return null
        val assignedAtValue = assignedAt ?: return null
        return CachedPublicAssignment(
            experimentId = experimentValue.id,
            experimentKey = experimentValue.key,
            variantId = variantValue.id,
            variantKey = variantValue.key,
            payload = variantValue.payload,
            valueType = variantValue.valueType,
            assignedAt = assignedAtValue,
            exposureMode = experimentValue.exposureMode,
            shouldReportExposure = experimentValue.shouldReportExposure ?: false,
            isHoldout = variantValue.isHoldout ?: false,
            target = variantValue.target?.toCachedTarget(),
        )
    }

    private fun AppActorExperimentTargetDTO.toCachedTarget(): CachedTarget {
        return CachedTarget(
            type = type,
            offeringId = offeringId,
            screenRevisionId = screenRevisionId,
            remoteConfigValueId = remoteConfigValueId,
        )
    }

    private companion object {
        const val CACHE_TTL_MILLIS: Long = 5 * 60 * 1_000L
        const val MAX_CLOCK_BACKWARD_DRIFT_MILLIS: Long = 5 * 60 * 1_000L
        const val EXPOSURE_PREFS_NAME = "appactor_experiment_exposures"
        const val EXPOSURE_KEYS_PREF = "reported_keys"
    }
}
