package com.appactor.android.managers

import android.os.Build
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.mappers.toModel
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.cache.AppActorCustomerCacheStore
import com.appactor.android.cache.AppActorOfflineProductCatalogStore
import com.appactor.android.internal.AppActorClock
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.storage.AppActorFoldedAppUser
import com.appactor.android.storage.isAnonymousAppUserId
import com.appactor.android.internal.runtime.appActorBackgroundScope
import com.appactor.android.internal.runtime.launchSharedRequest
import com.appactor.android.internal.runtime.throwIfCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.Locale

internal class AppActorCustomerManager(
    private val configuration: AppActorConfiguration,
    private val backendClient: AppActorBackendClient,
    private val cacheStore: AppActorCustomerCacheStore,
    private val identityStore: com.appactor.android.storage.AppActorIdentityStore,
    private val offeringsManager: AppActorOfferingsManager,
    private val offlineProductCatalogStore: AppActorOfflineProductCatalogStore,
    private val storeAdapter: AppActorStoreAdapter,
    private val dateProviderMillis: () -> Long = { AppActorClock.currentTimeMillis() },
    private val backgroundScope: CoroutineScope = appActorBackgroundScope(),
) {

    private val inflightMutex = Mutex()
    private val inFlight = linkedMapOf<String, CompletableDeferred<AppActorCustomerInfo>>()
    @Volatile
    private var lastLoadSource: AppActorDiagnosticsDataSource? = null
    private val offlineEntitlementManager = AppActorOfflineEntitlementManager(
        customerCacheStore = cacheStore,
        offlineProductCatalogStore = offlineProductCatalogStore,
        offeringsManager = offeringsManager,
        storeAdapter = storeAdapter,
        dateProviderMillis = dateProviderMillis,
        identityStore = identityStore,
    )

    suspend fun identify(): AppActorCustomerInfo {
        val resolvedAppUserId = identityStore.currentAppUserId
            ?: identityStore.ensureAppUserId()

        identityStore.setAppUserId(resolvedAppUserId)
        val response = backendClient.identify(
            AppActorIdentifyRequestDTO(
                appUserId = resolvedAppUserId,
                appVersion = appVersion(),
                sdkVersion = AppActorSDK.version,
                deviceLocale = Locale.getDefault().toLanguageTag(),
                deviceModel = Build.MODEL,
                osVersion = Build.VERSION.RELEASE,
                platformFlavor = configuration.options.platformInfo?.flavor?.trim()?.takeIf { it.isNotEmpty() },
                platformVersion = configuration.options.platformInfo?.version?.trim()?.takeIf { it.isNotEmpty() },
            )
        )
        val body = requireNotNull(response.body) { "Identify response body was null." }
        val mapped = body.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
        val finalAppUserId = body.appUserId ?: resolvedAppUserId
        identityStore.setAppUserId(finalAppUserId)
        identityStore.setLastRequestId(response.requestId)
        saveEnvelope(
            appUserId = finalAppUserId,
            envelope = body.copy(appUserId = finalAppUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
        )
        lastLoadSource = AppActorDiagnosticsDataSource.Network
        return mapped.copy(
            appUserId = finalAppUserId,
            verification = AppActorVerificationResult.from(response.signatureVerified),
        )
    }

    internal data class LoginOutcome(
        val customerInfo: AppActorCustomerInfo,
        val experimentStickyToken: String?,
        val signatureVerified: Boolean,
    )

    suspend fun logIn(
        currentAppUserId: String,
        newAppUserId: String,
        stickyToken: String? = null,
    ): AppActorCustomerInfo {
        return logInWithSticky(
            currentAppUserId = currentAppUserId,
            newAppUserId = newAppUserId,
            stickyToken = stickyToken,
        ).customerInfo
    }

    suspend fun logInWithSticky(
        currentAppUserId: String,
        newAppUserId: String,
        stickyToken: String? = null,
    ): LoginOutcome {
        val response = backendClient.login(
            request = AppActorLoginRequestDTO(
                currentAppUserId = currentAppUserId,
                newAppUserId = newAppUserId,
            ),
            stickyToken = stickyToken,
        )
        val body = requireNotNull(response.body) { "Login response body was null." }
        val finalAppUserId = body.appUserId.ifBlank { newAppUserId }
        val mapped = body.toCustomerEnvelope(finalAppUserId).toModel(
            productEntitlements = offeringsManager.currentProductEntitlements(),
        )
        identityStore.setAppUserId(finalAppUserId)
        // The backend folds an anonymous user into the one logged in to (see foldedAppUser).
        if (isAnonymousAppUserId(currentAppUserId) && finalAppUserId != currentAppUserId) {
            identityStore.setFoldedAppUser(AppActorFoldedAppUser(anonymousId = currentAppUserId, into = finalAppUserId))
        }
        identityStore.setLastRequestId(response.requestId ?: body.requestId)
        saveEnvelope(
            appUserId = finalAppUserId,
            envelope = body.toCustomerEnvelope(finalAppUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
        )
        lastLoadSource = AppActorDiagnosticsDataSource.Network
        val customerInfo = mapped.copy(
            appUserId = finalAppUserId,
            requestId = response.requestId ?: mapped.requestId,
            verification = AppActorVerificationResult.from(response.signatureVerified),
        )
        return LoginOutcome(
            customerInfo = customerInfo,
            experimentStickyToken = response.experimentStickyToken,
            signatureVerified = response.signatureVerified,
        )
    }

    suspend fun getCustomerInfo(
        appUserId: String,
        forceRefresh: Boolean = false,
    ): AppActorCustomerInfo {
        // No cache guard — always goes to network (ETag/304 handles bandwidth).
        // forceRefresh only controls: skip ETag (guarantee fresh 200) + skip in-flight dedup.
        // Never writes the identity: a fetch can outlive the session it was made for (a reset or
        // logout while it is in flight), and would then restore the previous user.
        if (forceRefresh) {
            return fetchCustomerInfo(appUserId, forceRefresh = true)
        }
        val task = inflightMutex.withLock {
            inFlight[appUserId] ?: CompletableDeferred<AppActorCustomerInfo>().also { task ->
                inFlight[appUserId] = task
                backgroundScope.launchSharedRequest(
                    request = task,
                    cleanup = {
                        inflightMutex.withLock {
                            if (inFlight[appUserId] === task) inFlight.remove(appUserId)
                        }
                    },
                    block = { fetchCustomerInfo(appUserId, forceRefresh = false) },
                )
            }
        }
        return task.await()
    }

    private suspend fun fetchCustomerInfo(
        appUserId: String,
        forceRefresh: Boolean,
    ): AppActorCustomerInfo {
        return try {
            val response = backendClient.getCustomer(
                appUserId = appUserId,
                eTag = cacheStore.eTag(appUserId = appUserId, forceRefresh = forceRefresh),
            )
            when {
                response.isNotModified -> {
                    val cached = cacheStore.handleNotModified(appUserId = appUserId, rotatedETag = response.eTag)
                        ?: cacheStore.load(appUserId)
                    if (cached != null && cached.payload.isNotBlank()) {
                        val decoded = decodeCachedCustomer(appUserId, cached.payload)
                        lastLoadSource = AppActorDiagnosticsDataSource.Cache
                        decoded.copy(
                            requestId = response.requestId ?: decoded.requestId,
                            verification = cached.verification,
                        )
                    } else {
                        // 304 but cache is missing/empty/corrupt — clear ETag and retry fresh 200.
                        cacheStore.clear(appUserId)
                        val retry = backendClient.getCustomer(appUserId = appUserId, eTag = null)
                        processFreshResponse(appUserId, retry)
                    }
                }

                else -> processFreshResponse(appUserId, response)
            }
        } catch (throwable: Throwable) {
            // A cancelled fetch is not answered from the cache.
            throwIfCancellation(throwable)
            val fallback = if (!forceRefresh) {
                cacheStore.load(appUserId)
                    ?.takeIf {
                        shouldFallbackToCache(throwable) &&
                            it.payload.isNotBlank() &&
                            isWithinOfflineGrace(it.cachedAtMillis)
                    }
                    ?.let {
                        val decoded = decodeCachedCustomer(appUserId, it.payload)
                        decoded.copy(verification = it.verification)
                    }
            } else {
                null
            }
            if (fallback != null) {
                lastLoadSource = AppActorDiagnosticsDataSource.Cache
                return fallback
            }
            throw throwable
        }
    }

    fun cachedInfo(appUserId: String): AppActorCustomerInfo? {
        val cached = cacheStore.load(appUserId)
            ?.takeIf { it.payload.isNotBlank() && isWithinOfflineGrace(it.cachedAtMillis) }
            ?: return null
        return runCatching {
            decodeCachedCustomer(appUserId, cached.payload).copy(verification = cached.verification)
        }.getOrNull()
    }

    fun lastLoadSource(): AppActorDiagnosticsDataSource? = lastLoadSource

    fun seedEnvelope(
        appUserId: String,
        envelope: AppActorCustomerEnvelopeDTO,
        eTag: String?,
        verified: Boolean,
    ) {
        saveEnvelope(appUserId, envelope, eTag, verified)
    }

    fun resetFreshness(appUserId: String) {
        cacheStore.resetFreshness(appUserId)
    }

    fun clearCache(appUserId: String) {
        cacheStore.clear(appUserId)
        lastLoadSource = null
    }

    fun isCustomerCacheFresh(appUserId: String): Boolean {
        val cached = cacheStore.load(appUserId) ?: return false
        return !cached.freshnessReset && isCacheFresh(cached.cachedAtMillis)
    }

    suspend fun activeEntitlementKeysOffline(appUserId: String): Set<String> {
        return offlineEntitlementManager.activeEntitlementKeysOffline(appUserId)
    }

    private fun decodeCachedCustomer(
        appUserId: String,
        payload: String,
    ): AppActorCustomerInfo {
        val envelope = AppActorBackendJson.instance.decodeFromString<AppActorCustomerEnvelopeDTO>(payload)
        return envelope.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
            .copy(
                appUserId = envelope.appUserId ?: appUserId,
            )
    }

    private fun saveEnvelope(
        appUserId: String,
        envelope: AppActorCustomerEnvelopeDTO,
        eTag: String?,
        verified: Boolean,
    ) {
        cacheStore.save(
            appUserId = appUserId,
            payload = AppActorBackendJson.instance.encodeToString(envelope),
            eTag = eTag,
            verified = verified,
        )
    }

    private fun processFreshResponse(
        appUserId: String,
        response: AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO>,
    ): AppActorCustomerInfo {
        val body = requireNotNull(response.body) { "Customer response body was null." }
        saveEnvelope(
            appUserId = appUserId,
            envelope = body.copy(appUserId = body.appUserId ?: appUserId),
            eTag = response.eTag,
            verified = response.signatureVerified,
        )
        lastLoadSource = AppActorDiagnosticsDataSource.Network
        return body.toModel(productEntitlements = offeringsManager.currentProductEntitlements())
            .copy(
                appUserId = body.appUserId ?: appUserId,
                requestId = response.requestId ?: body.requestId,
                verification = AppActorVerificationResult.from(response.signatureVerified),
            )
    }

    private fun appVersion(): String? {
        return runCatching {
            val packageManager = configuration.applicationContext.packageManager
            val packageName = configuration.applicationContext.packageName
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
    }

    private fun isCacheFresh(cachedAtMillis: Long): Boolean {
        val ageMillis = dateProviderMillis() - cachedAtMillis
        return ageMillis in -AppActorOfflineEntitlementManager.MAX_CLOCK_BACKWARD_DRIFT_MILLIS until FOREGROUND_TTL_MILLIS
    }

    private fun isWithinOfflineGrace(cachedAtMillis: Long): Boolean {
        val ageMillis = dateProviderMillis() - cachedAtMillis
        return ageMillis in -AppActorOfflineEntitlementManager.MAX_CLOCK_BACKWARD_DRIFT_MILLIS..
            AppActorOfflineEntitlementManager.CUSTOMER_CACHE_TTL_MILLIS
    }

    private fun shouldFallbackToCache(throwable: Throwable): Boolean {
        return when (throwable) {
            is AppActorBackendException.Network -> true
            is AppActorBackendException.Signature ->
                throwable.result == AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange
            // 429 too, as on iOS: a rate-limited user keeps the cached customer.
            is AppActorBackendException.Http -> throwable.statusCode >= 500 || throwable.statusCode == 429
            is IOException -> true
            is IllegalStateException -> true
            else -> false
        }
    }

    private companion object {
        const val FOREGROUND_TTL_MILLIS: Long = 5 * 60 * 1_000
    }
}

private fun AppActorLoginResponseDTO.toCustomerEnvelope(appUserId: String): AppActorCustomerEnvelopeDTO {
    return AppActorCustomerEnvelopeDTO(
        requestDate = requestDate,
        requestDateMs = requestDateMs,
        requestId = requestId,
        appUserId = appUserId,
        customer = customer,
    )
}
