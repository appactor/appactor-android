package com.appactor.android.api

import android.app.Activity
import android.app.Application
import android.content.Context
import com.appactor.android.pipeline.AppActorRetryConfiguration
import android.os.Handler
import android.os.Looper
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.decodeFallbackOfferings
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.GooglePlayStoreAdapter
import com.appactor.android.internal.runtime.AppActorCallbackState
import com.appactor.android.internal.runtime.AppActorLifecycleCoordinator
import com.appactor.android.internal.runtime.AppActorLifecycleCoordinatorHost
import com.appactor.android.internal.runtime.AppActorOperationSnapshot
import com.appactor.android.internal.runtime.AppActorRuntimeFactory
import com.appactor.android.internal.runtime.debugAttributes
import com.appactor.android.internal.runtime.throwIfCancellation
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.runtime.AppActorStartupCoordinator
import com.appactor.android.internal.runtime.AppActorStartupCoordinatorHost
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.managers.AppActorCustomerManager
import com.appactor.android.managers.AttributionUrl
import com.appactor.android.managers.shouldFallbackToCache
import com.appactor.android.managers.normalizeAlpha2Country
import com.appactor.android.managers.RECEIPT_FLUSH_TIMEOUT_MS
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttributesValidation
import com.appactor.android.models.AppActorAttribution
import com.appactor.android.models.AppActorConfigValue
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorExperiment
import com.appactor.android.models.AppActorExperimentAssignment
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorSubscriptionReplacementMode
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.models.AppActorPurchaseResult
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.internal.AppActorSDK
import com.appactor.android.models.AppActorRemoteConfigs
import com.appactor.android.models.AppActorVerificationResult
import com.appactor.android.models.toLegacyOptions
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.AppActorValidation
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import com.appactor.android.storage.isAnonymousAppUserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.util.Date

public object AppActor {
    public val shared: AppActor
        get() = this

    public val sdkVersion: String
        get() = AppActorSDK.version

    @Volatile
    private var runtime: AppActorRuntimeState? = null
    private val transitionMutex = Mutex()
    private var headlessDrain: Job? = null
    private var headlessContext: Context? = null
    private const val HEADLESS_DRAIN_TIMEOUT_MS = 60_000L
    private var preconfiguredCallbacks = AppActorCallbackState()
    // The app's bundled fallback offerings, for the whole process as on iOS: every runtime gets
    // it when installed, so it outlives reset(). Under the lock installRuntime takes.
    private var fallbackOfferingsDTO: AppActorOfferingsEnvelopeDTO? = null
    // One flow for the whole process, as iOS publishes customerInfo, so a collector taken before
    // configure() or held across a reset() keeps receiving.
    private val customerInfoStateFlow = MutableStateFlow(AppActorCustomerInfo.empty)

    @Volatile
    private var identityEpoch: Long = 0L

    @Volatile
    private var nextRuntimeSessionId: Long = 1L

    // The wipe of a reset() in progress; configure() is a no-op while it runs.
    private var resetWipe: CompletableDeferred<Unit>? = null
    private val installReferrerEnabled = java.util.concurrent.atomic.AtomicBoolean(false)

    internal var storeAdapterFactory: (AppActorConfiguration) -> AppActorStoreAdapter = { config ->
        GooglePlayStoreAdapter(config.applicationContext, directory = config.storageDirectory)
    }

    /** For tests, which share this object: reset() keeps the fallback offerings. */
    internal fun clearFallbackOfferings(): Unit = synchronized(this) { fallbackOfferingsDTO = null }

    private val runtimeFactory: AppActorRuntimeFactory
        get() = AppActorRuntimeFactory(
            storeAdapterFactory = storeAdapterFactory,
            appVersionProvider = ::currentAppVersion,
            countryProvider = ::currentCountryCode,
        )

    private val startupCoordinator: AppActorStartupCoordinator by lazy {
        AppActorStartupCoordinator(
            host = object : AppActorStartupCoordinatorHost {
                override suspend fun captureOperationSnapshot(
                    resolveAppUserId: Boolean,
                    awaitBootstrapCompletion: Boolean,
                ): AppActorOperationSnapshot {
                    return this@AppActor.captureOperationSnapshot(
                        resolveAppUserId = resolveAppUserId,
                        awaitBootstrapCompletion = awaitBootstrapCompletion,
                    )
                }

                override suspend fun syncCurrentPurchases(
                    snapshot: AppActorOperationSnapshot,
                ): AppActorCustomerInfo? {
                    return snapshot.runtime.paymentProcessor.syncLifecyclePurchases(
                        isLaunch = true,
                        appUserIdOverride = snapshot.appUserId,
                    )
                }

                override suspend fun retryDeadLetteredItems(
                    snapshot: AppActorOperationSnapshot,
                ): AppActorCustomerInfo? {
                    return snapshot.runtime.paymentProcessor.retryDeadLetteredItems()
                }

                override suspend fun prefetchOfferings(
                    runtimeState: AppActorRuntimeState,
                ): AppActorDiagnosticsDataSource? {
                    return runtimeState.offeringsManager.prefetchForBootstrap()
                }

                override suspend fun fetchCustomerInfo(
                    snapshot: AppActorOperationSnapshot,
                ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?> {
                    val info = snapshot.runtime.customerManager.getCustomerInfo(
                        appUserId = snapshot.appUserId,
                    )
                    return info to snapshot.runtime.customerManager.lastLoadSource()
                }

                override suspend fun persistCustomerInfoIfCurrent(
                    snapshot: AppActorOperationSnapshot,
                    info: AppActorCustomerInfo,
                ): Boolean {
                    return this@AppActor.persistCustomerInfoIfCurrent(snapshot, info)
                }

                override suspend fun publishCustomerInfoIfCurrent(
                    snapshot: AppActorOperationSnapshot,
                    info: AppActorCustomerInfo,
                    source: AppActorDiagnosticsDataSource?,
                ): Boolean {
                    return this@AppActor.publishCustomerInfoIfCurrent(snapshot, info, source)
                }

                override suspend fun seedOfflineCustomerInfoIfEmpty(
                    snapshot: AppActorOperationSnapshot,
                ): Boolean {
                    return this@AppActor.seedOfflineCustomerInfoIfEmpty(snapshot)
                }

                override suspend fun persistOfferingsSource(
                    runtimeSessionId: Long,
                    source: AppActorDiagnosticsDataSource?,
                ) {
                    this@AppActor.persistOfferingsSource(runtimeSessionId, source)
                }

                override suspend fun processPurchaseUpdates(
                    runtimeState: AppActorRuntimeState,
                    purchases: List<AppActorStorePurchase>,
                ): AppActorPurchaseUpdateProcessingResult? {
                    return runtimeState.paymentProcessor.processLivePurchaseUpdates(
                        purchases = purchases,
                    )
                }

                override suspend fun publishPurchaseUpdateIfCurrent(
                    runtimeState: AppActorRuntimeState,
                    result: AppActorPurchaseUpdateProcessingResult,
                ): Boolean {
                    return this@AppActor.publishPurchaseUpdateIfCurrent(runtimeState.sessionId, result)
                }

                override fun deliverOnMain(block: () -> Unit) {
                    this@AppActor.deliverOnMain(block)
                }

                override fun emitDebugEvent(
                    runtimeSessionId: Long,
                    category: AppActorDebugCategory,
                    level: com.appactor.android.models.AppActorLogLevel,
                    name: String,
                    message: String,
                    requestId: String?,
                    attributes: Map<String, String>,
                ) {
                    this@AppActor.emitDebugEvent(
                        runtimeSessionId = runtimeSessionId,
                        category = category,
                        level = level,
                        name = name,
                        message = message,
                        requestId = requestId,
                        attributes = attributes,
                    )
                }
            }
        )
    }

    private val lifecycleCoordinator: AppActorLifecycleCoordinator by lazy {
        AppActorLifecycleCoordinator(
            host = object : AppActorLifecycleCoordinatorHost {
                override fun currentRuntimeSnapshot(): AppActorRuntimeState? {
                    return this@AppActor.currentRuntimeSnapshot()
                }

                override suspend fun awaitStartupIfNeeded(runtimeState: AppActorRuntimeState) {
                    startupCoordinator.awaitStartupIfNeeded(runtimeState)
                }

                override suspend fun drainReceipts(runtimeState: AppActorRuntimeState) {
                    publishDrainedCustomerInfo(runtimeState.sessionId, runtimeState.paymentProcessor.drainAll())
                }

                override suspend fun flushPendingAttributes(runtimeState: AppActorRuntimeState) {
                    runtimeState.attributesManager.flushPendingForAllUsers()
                }

                override suspend fun syncPurchasesOnForeground(runtimeState: AppActorRuntimeState) {
                    this@AppActor.syncLifecyclePurchasesOnForeground(runtimeState)
                }

                override suspend fun refreshCustomerInfoIfNeeded(runtimeState: AppActorRuntimeState) {
                    this@AppActor.refreshCustomerInfoOnForeground(runtimeState)
                }

                override fun emitDebugEvent(
                    runtimeSessionId: Long,
                    category: AppActorDebugCategory,
                    level: com.appactor.android.models.AppActorLogLevel,
                    name: String,
                    message: String,
                    requestId: String?,
                    attributes: Map<String, String>,
                ) {
                    this@AppActor.emitDebugEvent(
                        runtimeSessionId = runtimeSessionId,
                        category = category,
                        level = level,
                        name = name,
                        message = message,
                        requestId = requestId,
                        attributes = attributes,
                    )
                }
            }
        )
    }

    public val appUserId: String?
        get() = currentRuntimeSnapshot()?.identityStore?.currentAppUserId

    public val isAnonymous: Boolean
        get() = appUserId?.let(::isAnonymousAppUserId) ?: true

    public val customerInfo: AppActorCustomerInfo
        get() = currentRuntimeSnapshot()?.lastCustomerInfo ?: AppActorCustomerInfo.empty

    public val customerInfoFlow: StateFlow<AppActorCustomerInfo> = customerInfoStateFlow.asStateFlow()

    public val cachedOfferings: AppActorOfferings?
        get() = currentRuntimeSnapshot()?.offeringsManager?.cached()

    public val cachedRemoteConfigs: AppActorRemoteConfigs?
        get() = currentRuntimeSnapshot()?.remoteConfigManager?.cached()

    // The listeners live in preconfiguredCallbacks; installRuntimeLocked copies them into the runtime.
    public var onCustomerInfoChanged: ((AppActorCustomerInfo) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onCustomerInfoChanged }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onCustomerInfoChanged = value)
                runtime?.let(::installRuntimeLocked)
            }
        }

    public var onReceiptPipelineEvent: ((AppActorReceiptPipelineEvent) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onReceiptPipelineEvent }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onReceiptPipelineEvent = value)
                runtime?.let(::installRuntimeLocked)
            }
        }

    /**
     * Called when a previously pending (deferred) purchase resolves.
     * Provides the product ID and updated customer info.
     */
    public var onDeferredPurchaseResolved: ((productId: String, customerInfo: AppActorCustomerInfo) -> Unit)?
        get() = synchronized(this) { preconfiguredCallbacks.onDeferredPurchaseResolved }
        set(value) {
            synchronized(this) {
                preconfiguredCallbacks = preconfiguredCallbacks.copy(onDeferredPurchaseResolved = value)
                runtime?.let(::installRuntimeLocked)
            }
        }

    /**
     * Sets a custom log handler that receives SDK log messages alongside Android Log.
     * Pass `null` to remove the handler.
     */
    public fun setLogHandler(
        handler: ((level: String, message: String, category: String, timestamp: String) -> Unit)?
    ) {
        AppActorLogger.logHandler = handler
    }

    /**
     * Sets the SDK log level at runtime.
     */
    public fun setLogLevel(level: com.appactor.android.models.AppActorLogLevel) {
        AppActorLogger.setLevel(level)
    }

    /**
     * Enables Google Play Install Referrer tracking.
     *
     * Must be called **after** `configure()`. Calling before configuration is a no-op.
     * Calling more than once is a no-op. The referrer fetch runs in the background
     * and does **not** block this call.
     *
     * ```kotlin
     * AppActor.configure(context, "pk_YOUR_PUBLIC_API_KEY")
     * AppActor.enableInstallReferrer()
     * ```
     */
    public fun enableInstallReferrer() {
        val currentRuntime = runtime ?: run {
            AppActorLogger.warn("enableInstallReferrer() called before configure() — ignored.")
            return
        }
        if (!installReferrerEnabled.compareAndSet(false, true)) return
        currentRuntime.scope.launch {
            var referrerRecorded = false
            try {
                val manager = com.appactor.android.billing.AppActorInstallReferrerManager(
                    context = currentRuntime.configuration.applicationContext,
                    identityStore = currentRuntime.identityStore,
                    attributesManager = currentRuntime.attributesManager,
                )
                referrerRecorded = manager.fetchReferrerOnce() != null
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                AppActorLogger.debug("Install referrer fetch failed: ${throwable.message}")
            } finally {
                if (!referrerRecorded) {
                    installReferrerEnabled.set(false)
                }
            }
        }
    }

    internal suspend fun configure(configuration: AppActorConfiguration) {
        lockedTransition("Failed to configure AppActor.") { configureInternal(configuration) }
    }

    public suspend fun configure(
        context: Context,
        apiKey: String,
        appUserId: String? = null,
        options: AppActorOptions = AppActorOptions(),
    ) {
        lockedTransition("Failed to configure AppActor.") {
            if (resetWipe != null || runtime != null) {
                return@lockedTransition
            }
            configureInternal(
                configuration = AppActorConfiguration(
                    context = context,
                    apiKey = apiKey,
                    appUserId = appUserId,
                    options = options.toLegacyOptions(),
                ),
            )
        }
    }

    // The wipe must finish even when the caller is cancelled.
    public suspend fun reset(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        val wipe = CompletableDeferred<Unit>()
        var earlierWipe: CompletableDeferred<Unit>? = null
        val currentRuntime = transitionMutex.withLock {
            stopHeadlessDrainLocked()
            headlessContext?.let(AppActorRetryConfiguration::clear)
            headlessContext = null
            bumpIdentityEpochLocked()
            // Under the lock the callback setters take too, so none can write the runtime back.
            val currentRuntime = synchronized(this@AppActor) {
                runtime?.also {
                    runtime = null
                    customerInfoStateFlow.value = AppActorCustomerInfo.empty
                }
            } ?: run {
                earlierWipe = resetWipe
                return@withLock null
            }
            resetWipe = wipe
            currentRuntime.lifecycleCallbacks?.let { callbacks ->
                (currentRuntime.configuration.applicationContext as? Application)
                    ?.unregisterActivityLifecycleCallbacks(callbacks)
            }
            currentRuntime
        }
        if (currentRuntime == null) {
            // A reset that finds nothing configured still returns only once an earlier one has
            // finished wiping, so a configure() after it is not skipped or wiped.
            earlierWipe?.await()
            return@withContext
        }

        try {
            val currentAppUserId = currentRuntime.identityStore.currentAppUserId
            currentRuntime.paymentProcessor.onDeferredPurchaseResolved = null
            currentRuntime.paymentProcessor.shutdown()
            currentRuntime.scope.cancel()
            currentRuntime.storeAdapter.shutdown()
            currentRuntime.scope.coroutineContext[Job]?.join()
            // A damaged store must not prevent the other stores from forgetting this user.
            var failure: Exception? = null
            suspend fun clearStore(clear: suspend () -> Unit) {
                try {
                    clear()
                } catch (error: Exception) {
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
            }
            installReferrerEnabled.set(false)
            clearStore { currentRuntime.remoteConfigManager.clearCache(currentAppUserId) }
            clearStore { currentRuntime.experimentManager.clearCache(null) }
            clearStore { currentRuntime.attributesManager.clearQueue() }
            clearStore { currentRuntime.identityStore.clearIdentity() }
            // The session's own stores reject later writes from operations still in flight.
            clearStore { currentRuntime.eTagManager.wipe() }
            clearStore { currentRuntime.receiptQueueStore.wipe() }
            clearStore { currentRuntime.postedLedgerStore.wipe() }
            clearStore { currentRuntime.paymentProcessor.wipePendingPurchases() }
            failure?.let { throw it }
        } catch (throwable: Throwable) {
            // A reset waiting on this one must not report a wipe that did not happen.
            wipe.completeExceptionally(throwable)
            throw throwable
        } finally {
            transitionMutex.withLock {
                resetWipe = null
            }
            wipe.complete(Unit)
        }
    }

    internal suspend fun identify(): AppActorCustomerInfo {
        cancelStartupBeforeTransition()
        val (info, callback) = lockedTransition("Failed to identify.") {
            bumpIdentityEpochLocked()
            val currentRuntime = requireConfiguredRuntime()
            val info = currentRuntime.customerManager.identify()
            persistCustomerInfoLocked(currentRuntime, info)
            info to publishCustomerInfoLocked(
                currentRuntime = currentRuntime,
                info = info,
                source = currentRuntime.customerManager.lastLoadSource(),
            )
        }
        deliverOnMain {
            callback?.invoke(info)
        }
        return info
    }

    public suspend fun logIn(newAppUserId: String): AppActorCustomerInfo {
        cancelStartupBeforeTransition()
        val (info, callbacks, profileContextTarget) = lockedTransition("Failed to log in.") {
            bumpIdentityEpochLocked()
            val currentRuntime = requireConfiguredRuntime()
            AppActorValidation.validateAppUserId(newAppUserId)
            val currentAppUserId = currentRuntime.identityStore.currentAppUserId
                ?: currentRuntime.identityStore.ensureAppUserId()
            val callbacks = mutableListOf<Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>>()
            var transitionResults = emptyList<AppActorPurchaseUpdateProcessingResult>()
            currentRuntime.paymentProcessor.beginIdentityTransition()
            val (info, targetAppUserId) = try {
                flushOutgoingUserAttributes(currentRuntime, currentAppUserId)
                currentRuntime.paymentProcessor.drainAll()
                val isCurrentAnonymous = isAnonymousAppUserId(currentAppUserId)
                val incomingAnonymousStickyToken = if (isCurrentAnonymous) {
                    currentRuntime.experimentManager.stickyTokenFor(currentAppUserId)
                } else {
                    null
                }
                val loginOutcome = currentRuntime.customerManager.logInWithSticky(
                    currentAppUserId = currentAppUserId,
                    newAppUserId = newAppUserId,
                    stickyToken = incomingAnonymousStickyToken,
                )
                val info = loginOutcome.customerInfo
                val source = currentRuntime.customerManager.lastLoadSource()
                val loginTargetUserId = currentRuntime.identityStore.currentAppUserId
                    ?: info.appUserId
                    ?: newAppUserId
                // Publish the committed identity even if a subsequent cache or queue write fails.
                callbacks += Triple(publishCustomerInfoLocked(currentRuntime, info, source), info, identityEpoch)
                // Only once the login has succeeded: move/reconcile queued writes from an
                // anonymous user into the target identity before any post-login flush runs.
                if (isCurrentAnonymous && loginTargetUserId != currentAppUserId) {
                    currentRuntime.attributesManager.moveQueuedMutations(
                        fromAppUserId = currentAppUserId,
                        toAppUserId = loginTargetUserId,
                    )
                }
                // A failed login leaves the user as they were, caches included.
                if (currentAppUserId != currentRuntime.identityStore.currentAppUserId) {
                    currentRuntime.customerManager.clearCache(currentAppUserId)
                }
                currentRuntime.remoteConfigManager.clearCache(currentAppUserId)
                currentRuntime.experimentManager.clearCache(
                    appUserId = currentAppUserId,
                    clearStickyToken = isCurrentAnonymous || currentAppUserId != loginTargetUserId,
                )
                if (isCurrentAnonymous) {
                    loginOutcome.experimentStickyToken?.let { resignedToken ->
                        currentRuntime.experimentManager.adoptStickyToken(
                            appUserId = loginTargetUserId,
                            token = resignedToken,
                            verified = loginOutcome.signatureVerified,
                        )
                    }
                }
                info to loginTargetUserId
            } finally {
                transitionResults = currentRuntime.paymentProcessor.endIdentityTransition()
            }
            transitionResults.forEach { result ->
                purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, result)?.let(callbacks::add)
            }
            Triple(info, callbacks, currentRuntime to targetAppUserId)
        }
        callbacks.forEach { (callback, callbackInfo, epoch) ->
            deliverOnMainIfCurrent(profileContextTarget.first.sessionId, epoch) {
                callback?.invoke(callbackInfo)
            }
        }
        scheduleAutomaticProfileContextSyncAfterIdentityTransition(
            runtimeState = profileContextTarget.first,
            appUserId = profileContextTarget.second,
        )
        return info
    }

    public suspend fun logOut() {
        cancelStartupBeforeTransition()
        val (callbacks, profileContextTarget) = lockedTransition("Failed to log out.") {
            bumpIdentityEpochLocked()
            val currentRuntime = requireConfiguredRuntime()
            val currentAppUserId = currentRuntime.identityStore.currentAppUserId
                ?: currentRuntime.identityStore.ensureAppUserId()
            if (isAnonymousAppUserId(currentAppUserId)) {
                throw AppActorError.InvalidConfiguration(
                    "logOut() called on an anonymous user. Use logIn() to switch identity."
                )
            }

            var transitionResults = emptyList<AppActorPurchaseUpdateProcessingResult>()
            currentRuntime.paymentProcessor.beginIdentityTransition()
            val callbacks = try {
                flushOutgoingUserAttributes(currentRuntime, currentAppUserId)
                currentRuntime.paymentProcessor.drainAll()
                currentRuntime.customerManager.clearCache(currentAppUserId)
                currentRuntime.remoteConfigManager.clearCache(currentAppUserId)
                currentRuntime.experimentManager.clearCache(currentAppUserId)
                val callbacks = mutableListOf<Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>>()
                val newAppUserId = currentRuntime.identityStore.newAnonymousAppUserId()
                callbacks += Triple(
                    publishCustomerInfoLocked(
                        currentRuntime,
                        AppActorCustomerInfo.empty,
                        AppActorDiagnosticsDataSource.Unknown,
                    ),
                    AppActorCustomerInfo.empty,
                    identityEpoch,
                )
                callbacks to newAppUserId
            } finally {
                transitionResults = currentRuntime.paymentProcessor.endIdentityTransition()
            }
            transitionResults.forEach { result ->
                purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, result)?.let(callbacks.first::add)
            }
            callbacks.first to (currentRuntime to callbacks.second)
        }
        callbacks.forEach { (callback, info, epoch) ->
            deliverOnMainIfCurrent(profileContextTarget.first.sessionId, epoch) {
                callback?.invoke(info)
            }
        }
        scheduleAutomaticProfileContextSyncAfterIdentityTransition(
            runtimeState = profileContextTarget.first,
            appUserId = profileContextTarget.second,
        )
    }

    public suspend fun offerings(): AppActorOfferings {
        return offerings(forceRefresh = false)
    }

    public suspend fun offerings(forceRefresh: Boolean): AppActorOfferings {
        val currentRuntime = requireConfiguredRuntime()
        val appUserId = currentRuntime.identityStore.currentAppUserId
            ?: currentRuntime.identityStore.ensureAppUserId()
        currentRuntime.experimentManager.refreshIfNeededForOfferingOverride(
            appUserId = appUserId,
            forceRefresh = forceRefresh,
        )
        return currentRuntime.offeringsManager.getOfferings(forceRefresh = forceRefresh).also {
            persistOfferingsSource(
                runtimeSessionId = currentRuntime.sessionId,
                source = currentRuntime.offeringsManager.lastLoadSource(),
            )
        }
    }

    /**
     * Fetches offerings (see [offerings]) and returns the one with the given
     * [AppActorOffering.offeringKey], or `null` if the app has no such offering.
     *
     * ```kotlin
     * AppActor.shared.offering("onboarding")?.annual?.let { AppActor.shared.purchase(activity, it) }
     * ```
     */
    public suspend fun offering(offeringKey: String): AppActorOffering? =
        offerings().offering(offeringKey)

    /**
     * Sets bundled JSON as fallback offerings for first-launch offline scenarios: a saved
     * `GET /v1/payment/offerings` body (`{"data": {…}}`) or its `data` object, as on iOS.
     * The fallback is used only when both network and disk cache fail.
     * Fallback offerings are immediately stale — the next call triggers a network refresh.
     *
     * Can be called before or after [configure]. The fallback stays set across [reset].
     */
    public fun setFallbackOfferings(jsonData: ByteArray) {
        loadFallbackOfferings { jsonData }
    }

    /** Reads from the current position. The caller owns and closes the stream. */
    public fun setFallbackOfferings(inputStream: InputStream) {
        loadFallbackOfferings { inputStream.readBytes() }
    }

    public fun setFallbackOfferings(file: File) {
        loadFallbackOfferings { file.readBytes() }
    }

    private inline fun loadFallbackOfferings(read: () -> ByteArray) {
        val dto = try {
            decodeFallbackOfferings(read().decodeToString())
        } catch (error: Exception) {
            throw AppActorError.Decoding(error.message ?: "Invalid fallback offerings JSON", error)
        }
        synchronized(this) {
            fallbackOfferingsDTO = dto
            runtime?.offeringsManager?.setFallbackOfferings(dto)
        }
    }

    public suspend fun getCustomerInfo(): AppActorCustomerInfo {
        return getCustomerInfo(forceRefresh = false)
    }

    internal suspend fun getCustomerInfo(forceRefresh: Boolean = false): AppActorCustomerInfo {
        val initialRuntime = currentRuntimeSnapshot()
        if (!forceRefresh && initialRuntime != null) {
            val currentUserId = initialRuntime.identityStore.currentAppUserId
            val hasLocalCache = initialRuntime.lastCustomerInfo != AppActorCustomerInfo.empty ||
                (currentUserId != null && initialRuntime.customerManager.cachedInfo(currentUserId) != null)
            if (!hasLocalCache) {
                awaitStartupIfNeeded(initialRuntime)
            }
        }
        return executeGuardedRead(resolveAppUserId = true) { snapshot ->
            val (info, source) = try {
                snapshot.runtime.customerManager.getCustomerInfo(
                    appUserId = snapshot.appUserId,
                    forceRefresh = forceRefresh,
                ) to snapshot.runtime.customerManager.lastLoadSource()
            } catch (throwable: Throwable) {
                throwIfCancellation(throwable)
                val error = throwable.toPublicAppActorError("Failed to fetch customer info.")
                if (!shouldFallbackToCache(error)) throw error
                val offlineKeys = snapshot.runtime.customerManager.activeEntitlementKeysOffline(snapshot.appUserId)
                // Only now, since the offline keys read the cache while it is fresh: reset its
                // freshness so the staleness timer retries at once.
                snapshot.runtime.customerManager.resetFreshness(snapshot.appUserId)
                if (offlineKeys.isEmpty()) throw error
                val baseCustomer = snapshot.runtime.lastCustomerInfo
                buildOfflineCustomerInfo(
                    appUserId = snapshot.appUserId,
                    baseCustomer = baseCustomer,
                    offlineKeys = offlineKeys,
                ) to AppActorDiagnosticsDataSource.Offline
            }

            if (persistCustomerInfoIfCurrent(snapshot, info)) {
                publishCustomerInfoIfCurrent(snapshot, info, source)
            }
            info
        }
    }

    private fun buildOfflineCustomerInfo(
        appUserId: String,
        baseCustomer: AppActorCustomerInfo,
        offlineKeys: Set<String>,
    ): AppActorCustomerInfo {
        val updatedEntitlements = baseCustomer.entitlements.mapValues { (key, existing) ->
            if (key in offlineKeys) existing else existing.copy(isActive = false)
        } + offlineKeys.associateWith { key ->
            val existing = baseCustomer.entitlements[key]
            if (existing != null && existing.isActive) {
                existing
            } else if (existing != null) {
                existing.copy(isActive = true, expirationDate = null, gracePeriodExpiresAt = null)
            } else {
                AppActorEntitlementInfo(identifier = key, isActive = true)
            }
        }
        return AppActorCustomerInfo(
            entitlements = updatedEntitlements,
            subscriptions = baseCustomer.subscriptions,
            nonSubscriptions = baseCustomer.nonSubscriptions,
            consumableBalances = baseCustomer.consumableBalances,
            tokenBalance = baseCustomer.tokenBalance,
            snapshotDate = baseCustomer.snapshotDate,
            appUserId = appUserId,
            requestId = baseCustomer.requestId,
            requestDate = baseCustomer.requestDate,
            firstSeen = baseCustomer.firstSeen,
            lastSeen = baseCustomer.lastSeen,
            managementUrl = baseCustomer.managementUrl,
            isComputedOffline = true,
            productEntitlements = baseCustomer.productEntitlements,
            verification = AppActorVerificationResult.VerifiedOnDevice,
        )
    }

    /**
     * Cold-start offline seed: when no entitlement state has been published yet (e.g.
     * reinstall with no cached customer), derive active entitlements from local Play
     * Billing purchases and publish them so premium renders before the network refresh.
     * Never downgrades a real value — only seeds while the published customer is still empty.
     */
    internal suspend fun seedOfflineCustomerInfoIfEmpty(snapshot: AppActorOperationSnapshot): Boolean {
        // Cheap pre-check to skip the Play Billing query when a value is already published.
        if ((currentRuntimeSnapshot()?.lastCustomerInfo ?: AppActorCustomerInfo.empty) != AppActorCustomerInfo.empty) {
            return false
        }
        val offlineKeys = snapshot.runtime.customerManager.activeEntitlementKeysOffline(snapshot.appUserId)
        if (offlineKeys.isEmpty()) return false

        // Publish from an empty base, re-checking emptiness inside the publish lock (the same
        // lock the concurrent purchase-update publisher uses) so the seed never overwrites a
        // real value that landed while the Play Billing query above was in flight.
        val info = buildOfflineCustomerInfo(
            appUserId = snapshot.appUserId,
            baseCustomer = AppActorCustomerInfo.empty,
            offlineKeys = offlineKeys,
        )
        return publishCustomerInfoIfCurrent(
            snapshot = snapshot,
            info = info,
            source = AppActorDiagnosticsDataSource.Offline,
            guard = { it.lastCustomerInfo == AppActorCustomerInfo.empty },
        )
    }

    internal fun isConfigured(): Boolean = synchronized(this) { runtime != null }

    internal fun captureOsRetryJobProcessor(): com.appactor.android.pipeline.AppActorPaymentProcessor? =
        synchronized(this) {
            runtime?.takeIf { it.identityStore.currentAppUserId != null }?.paymentProcessor
        }

    private suspend fun stopHeadlessDrainLocked() {
        // Only the worker owns the stores. Its cleanup never takes transitionMutex.
        headlessDrain?.cancelAndJoin()
        headlessDrain = null
    }

    internal suspend fun drainAfterProcessDeath(
        context: Context,
        timeoutMillis: Long = HEADLESS_DRAIN_TIMEOUT_MS,
    ): Boolean = supervisorScope {
        // Register before starting I/O so configure/reset can always take over the queue.
        val worker = transitionMutex.withLock {
            if (resetWipe != null || runtime != null || headlessDrain != null) return@supervisorScope false
            headlessContext = context.applicationContext
            async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                withTimeoutOrNull(timeoutMillis) {
                    val config = AppActorRetryConfiguration.load(context) ?: return@withTimeoutOrNull false
                    val queue = com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore(context, config.storageDirectory)
                    if (queue.snapshot().none { it.phase != com.appactor.android.storage.AppActorReceiptQueuePhase.DeadLettered }) {
                        return@withTimeoutOrNull false
                    }
                    runtimeFactory.drainHeadless(config, queue)
                } ?: true
            }.also { headlessDrain = it }
        }
        try {
            worker.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            false // The SDK took over. Do not overwrite its retry schedule.
        } finally {
            withContext(NonCancellable) {
                worker.join()
                transitionMutex.withLock {
                    if (headlessDrain === worker) headlessDrain = null
                }
            }
        }
    }

    internal suspend fun drainPendingReceiptsForScheduler(): Boolean {
        val snapshot = synchronized(this) {
            runtime?.let { current ->
                AppActorOperationSnapshot(
                    runtime = current,
                    epoch = identityEpoch,
                    appUserId = current.identityStore.currentAppUserId ?: return false,
                )
            }
        } ?: return false
        return snapshot.runtime.paymentProcessor.drainForScheduler()
    }

    public suspend fun activeEntitlementKeysOffline(): Set<String> {
        val snapshot = captureOperationSnapshot(resolveAppUserId = true)
        return snapshot.runtime.customerManager.activeEntitlementKeysOffline(snapshot.appUserId)
    }

    /**
     * Sets developer-defined custom attributes. Keys starting with `$` or
     * `appactor.` are reserved for AppActor system/profile context helpers.
     * A `null` value unsets that custom attribute.
     */
    public suspend fun setAttributes(attributes: Map<String, AppActorAttributeValue?>) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setAttributes(
                appUserId = snapshot.appUserId,
                attributes = attributes,
            )
        }
    }

    public suspend fun setAttribute(
        key: String,
        value: AppActorAttributeValue,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setAttribute(
                appUserId = snapshot.appUserId,
                key = key,
                value = value,
            )
        }
    }

    public suspend fun unsetAttribute(key: String) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.unsetAttribute(
                appUserId = snapshot.appUserId,
                key = key,
            )
        }
    }

    public suspend fun setEmail(email: String?) {
        email?.let(AppActorAttributesValidation::validateEmail)
        setReservedString(AppActorAttributeReservedKeys.email, email)
    }

    public suspend fun setDisplayName(displayName: String?) {
        setReservedString(AppActorAttributeReservedKeys.displayName, displayName)
    }

    public suspend fun setPhoneNumber(phoneNumber: String?) {
        phoneNumber?.let(AppActorAttributesValidation::validatePhoneNumber)
        setReservedString(AppActorAttributeReservedKeys.phoneNumber, phoneNumber)
    }

    /** Updates only the supplied DMA and IAB TCF signals. Omitted fields are unchanged. */
    public suspend fun setAdConsent(
        adUserData: Boolean? = null,
        adPersonalization: Boolean? = null,
        tcString: String? = null,
    ) {
        val values = buildMap {
            adUserData?.let { put(AppActorAttributeReservedKeys.adUserData, AppActorAttributeValue.bool(it)) }
            adPersonalization?.let { put(AppActorAttributeReservedKeys.adPersonalization, AppActorAttributeValue.bool(it)) }
            tcString?.let {
                require(isValidTcString(it)) { "Invalid TC string." }
                put(AppActorAttributeReservedKeys.tcString, AppActorAttributeValue.string(it))
            }
        }
        if (values.isEmpty()) return
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setAttributes(snapshot.appUserId, values, allowReservedKeys = true)
        }
    }

    /** Explicitly reads the default preferences once. Never invoked automatically. */
    public suspend fun collectIabTcfConsent() {
        executeWrite { snapshot ->
            val context = snapshot.runtime.configuration.applicationContext
            val tcString = try {
                context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
                    .getString("IABTCF_TCString", null)
            } catch (_: ClassCastException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalStateException) {
                null
            } ?: return@executeWrite
            if (isValidTcString(tcString) && tcString.matches(Regex("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*"))) {
                snapshot.runtime.attributesManager.setReservedString(
                    snapshot.appUserId, AppActorAttributeReservedKeys.tcString, tcString,
                )
            }
        }
    }

    private fun isValidTcString(value: String): Boolean =
        value.isNotEmpty() && value.length <= 1024 && value.toByteArray().size <= 1024 &&
            value.none { it.isWhitespace() || it == '\u0085' || it == '\u200B' || it == '\uFEFF' }

    public suspend fun setPushToken(pushToken: String?) {
        setReservedString(AppActorAttributeReservedKeys.fcmToken, pushToken)
    }

    /**
     * Collects optional device identifiers. Privacy-safe profile context is sent
     * automatically during configure.
     */
    public suspend fun collectDeviceIdentifiers() {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.collectDeviceIdentifiers(snapshot.appUserId) {
                runtime?.sessionId == snapshot.runtime.sessionId &&
                    identityEpoch == snapshot.epoch &&
                    snapshot.runtime.identityStore.currentAppUserId == snapshot.appUserId
            }
        }
    }

    /**
     * Sets or clears an integration identifier on the integration-identifiers endpoint.
     */
    public suspend fun setIntegrationIdentifier(
        type: String,
        value: String?,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setIntegrationIdentifier(
                appUserId = snapshot.appUserId,
                type = type,
                value = value,
                isCurrent = {
                    runtime?.sessionId == snapshot.runtime.sessionId &&
                        identityEpoch == snapshot.epoch &&
                        snapshot.runtime.identityStore.currentAppUserId == snapshot.appUserId
                },
            )
        }
    }

    public suspend fun unsetIntegrationIdentifier(type: String) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.unsetIntegrationIdentifier(
                appUserId = snapshot.appUserId,
                type = type,
            )
        }
    }

    public suspend fun setIntegrationIdentifier(
        type: AppActorIntegrationIdentifier,
        value: String?,
    ) {
        setIntegrationIdentifier(type.wireValue, value)
    }

    public suspend fun unsetIntegrationIdentifier(type: AppActorIntegrationIdentifier) {
        unsetIntegrationIdentifier(type.wireValue)
    }

    /** Collects only supported click IDs and campaign fields from an incoming link. */
    public suspend fun collectAttributionFromUrl(url: String) {
        val fields = AttributionUrl.parse(url)
        if (fields.isEmpty()) return
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.collectAttributionFromUrl(snapshot.appUserId, fields)
        }
    }

    /**
     * Sends acquisition attribution on the attribution endpoint.
     */
    public suspend fun updateAttribution(
        provider: String,
        network: String? = null,
        campaign: String? = null,
        adGroup: String? = null,
        ad: String? = null,
        creative: String? = null,
        keyword: String? = null,
        source: String? = null,
        medium: String? = null,
        clickId: String? = null,
        identifiers: Map<String, String> = emptyMap(),
        metadata: Map<String, AppActorAttributeValue> = emptyMap(),
        observedAt: Date? = null,
    ) {
        updateAttribution(
            AppActorAttribution(
                provider = provider,
                network = network,
                campaign = campaign,
                adGroup = adGroup,
                ad = ad,
                creative = creative,
                keyword = keyword,
                source = source,
                medium = medium,
                clickId = clickId,
                identifiers = identifiers,
                metadata = metadata,
                observedAt = observedAt,
            )
        )
    }

    public suspend fun updateAttribution(attribution: AppActorAttribution) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.updateAttribution(
                appUserId = snapshot.appUserId,
                attribution = attribution,
            )
        }
    }

    public suspend fun getRemoteConfigs(): AppActorRemoteConfigs {
        return executeGuardedRead(resolveAppUserId = true) { snapshot ->
            val configs = snapshot.runtime.remoteConfigManager.getRemoteConfigs(appUserId = snapshot.appUserId)
            persistLastRequestIdIfCurrent(snapshot, snapshot.runtime.remoteConfigManager.requestId())
            persistRemoteConfigSource(
                snapshot = snapshot,
                source = snapshot.runtime.remoteConfigManager.lastLoadSource(),
            )
            configs
        }
    }

    public fun getRemoteConfig(key: String): AppActorConfigValue? {
        return cachedRemoteConfigs?.get(key)
    }

    public fun getRemoteConfigBool(key: String): Boolean? = getRemoteConfig(key)?.boolValue

    public fun getRemoteConfigString(key: String): String? = getRemoteConfig(key)?.stringValue

    public fun getRemoteConfigNumber(key: String): Double? = getRemoteConfig(key)?.doubleValue

    public fun getRemoteConfigInt(key: String): Int? = getRemoteConfig(key)?.intValue

    /**
     * Resolves the user's standing in an experiment (via cached 5-minute batch assignments, or
     * evaluating active experiments on cache miss / expiry). Automatically reports deduped
     * explicit exposures when served. Never `null`: when not enrolled, reports
     * `isEnrolled == false`, `variantKey == null`, and typed getters return their defaults.
     */
    public suspend fun experiment(experimentKey: String): AppActorExperiment =
        AppActorExperiment(experimentKey, getExperimentAssignment(experimentKey))

    public suspend fun getExperimentAssignment(experimentKey: String): AppActorExperimentAssignment? {
        if (experimentKey.isBlank()) {
            throw AppActorError.InvalidConfiguration("experimentKey must not be blank.")
        }
        return executeGuardedRead(resolveAppUserId = true) { snapshot ->
            val assignment = snapshot.runtime.experimentManager.getAssignment(
                experimentKey = experimentKey,
                appUserId = snapshot.appUserId,
            )
            persistLastRequestIdIfCurrent(snapshot, snapshot.runtime.experimentManager.requestId())
            assignment
        }
    }

    public suspend fun getStorefront(): AppActorStorefront? {
        val currentRuntime = currentRuntimeSnapshot() ?: return null
        awaitStartupIfNeeded(currentRuntime)
        return currentRuntimeSnapshot()
            ?.takeIf { it.sessionId == currentRuntime.sessionId }
            ?.storeAdapter
            ?.currentStorefront()
    }

    public fun getStoreCapabilities(): Set<AppActorStoreCapability> {
        return currentRuntimeSnapshot()
            ?.storeAdapter
            ?.currentCapabilities()
            .orEmpty()
    }

    public fun canMakePurchases(
        requiredCapabilities: Set<AppActorStoreCapability> = emptySet(),
    ): Boolean {
        return currentRuntimeSnapshot()
            ?.storeAdapter
            ?.canMakePurchases(requiredCapabilities)
            ?: false
    }

    public suspend fun purchase(
        activity: Activity,
        appActorPackage: AppActorPackage,
        placement: String? = null,
        oldPurchaseToken: String? = null,
        replacementMode: AppActorSubscriptionReplacementMode? = null,
    ): AppActorPurchaseResult {
        val activityRef = java.lang.ref.WeakReference(activity)
        require(appActorPackage.productId.isNotBlank()) {
            "purchase package must contain a non-blank productId."
        }
        return executeWrite { snapshot ->
            val targetActivity = activityRef.get()
                ?: throw AppActorError.PurchaseFailed("Activity is no longer available to start purchase.")
            val result = snapshot.runtime.paymentProcessor.purchase(
                activity = targetActivity,
                appActorPackage = appActorPackage,
                appUserIdOverride = snapshot.appUserId,
                placement = placement,
                oldPurchaseToken = oldPurchaseToken,
                replacementMode = replacementMode,
            )
            handlePurchaseResult(snapshot, result)
            result
        }
    }

    public suspend fun restorePurchases(): AppActorCustomerInfo =
        executeStoreSync { snapshot ->
            val info = snapshot.runtime.paymentProcessor.restorePurchases(
                appUserIdOverride = snapshot.appUserId,
            )
            if (persistCustomerInfoIfCurrent(snapshot, info)) {
                publishCustomerInfoIfCurrent(snapshot, info, AppActorDiagnosticsDataSource.Network)
            }
            info
        }

    /** Recovery hook for plugin bridges. Drains queued receipts before refreshing the customer. */
    public suspend fun drainReceiptQueueAndRefreshCustomer(): AppActorCustomerInfo =
        executeGuardedRead(resolveAppUserId = true) { snapshot ->
            snapshot.runtime.paymentProcessor.drainAll()
            refreshCurrentUsersCustomerInfo(snapshot)
        }

    public suspend fun syncPurchases(): AppActorCustomerInfo =
        executeStoreSync { snapshot ->
            snapshot.runtime.paymentProcessor.syncCurrentPurchases(appUserIdOverride = snapshot.appUserId)
            refreshCurrentUsersCustomerInfo(snapshot)
        }

    private suspend fun refreshCurrentUsersCustomerInfo(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo {
        // The call before may have adopted a canonical id, so fetch for whoever is current now.
        val info = snapshot.runtime.customerManager.getCustomerInfo(
            appUserId = snapshot.runtime.identityStore.currentAppUserId ?: snapshot.appUserId,
        )
        if (persistCustomerInfoIfCurrent(snapshot, info)) {
            publishCustomerInfoIfCurrent(
                snapshot = snapshot,
                info = info,
                source = snapshot.runtime.customerManager.lastLoadSource(),
            )
        }
        return info
    }

    private suspend fun configureInternal(configuration: AppActorConfiguration) {
        if (resetWipe != null || runtime != null) return
        bumpIdentityEpochLocked()
        stopHeadlessDrainLocked()
        AppActorLogger.applyOverride(configuration.options.logLevel)
        val runtimeSessionId = nextRuntimeSessionId()
        var newRuntime = installRuntime(
            runtimeFactory.create(
                configuration = configuration,
                sessionId = runtimeSessionId,
                onPipelineEvent = { event -> publishReceiptPipelineEvent(runtimeSessionId, event) },
            )
        )
        runCatching { AppActorRetryConfiguration.save(configuration) }.onFailure {
            AppActorRetryConfiguration.clear(configuration.applicationContext)
            AppActorLogger.warn("Could not persist receipt retry configuration")
        }
        customerInfoStateFlow.value = newRuntime.lastCustomerInfo
        newRuntime.paymentProcessor.onRetryWakeDrained = { info -> publishDrainedCustomerInfo(runtimeSessionId, info) }
        val lifecycleCallbacks = lifecycleCoordinator.registerLifecycleCallbacksIfNeeded(newRuntime)
        if (lifecycleCallbacks != null) {
            newRuntime = installRuntime(newRuntime.copy(lifecycleCallbacks = lifecycleCallbacks))
        }
        emitDebugEvent(
            runtimeSessionId = runtimeSessionId,
            category = AppActorDebugCategory.Lifecycle,
            level = com.appactor.android.models.AppActorLogLevel.Info,
            name = "configured",
            message = "AppActor configured.",
            attributes = debugAttributes(
                "environment" to configuration.environment.name,
                "app_user_id" to newRuntime.identityStore.currentAppUserId,
                "platform_flavor" to configuration.options.platformInfo?.flavor,
                "platform_version" to configuration.options.platformInfo?.version,
            ),
        )

        val startupHandles = startupCoordinator.start(newRuntime)
        val flushRuntime = installRuntime(
            newRuntime.copy(
                bootstrapCompletionJob = startupHandles.bootstrapCompletionJob,
                purchaseUpdatesJob = startupHandles.purchaseUpdatesJob,
            )
        )
        flushRuntime.scope.launch {
            // After bootstrap, whose profile-context phase flushes the current user: run first,
            // this would hold that user's flush lock and hold the startup chain back.
            flushRuntime.bootstrapCompletionJob?.join()
            // A failure here (an invalid API key's 401, say) used to crash the app.
            flushAttributesBestEffort("after configure") {
                flushRuntime.attributesManager.flushPendingForAllUsers()
            }
        }
    }

    /**
     * Makes [newRuntime] current, with the listeners and fallback offerings as they are now. Under
     * the lock their setters take, so one set while configure() builds the runtime is not lost.
     */
    private fun installRuntime(newRuntime: AppActorRuntimeState): AppActorRuntimeState =
        synchronized(this) { installRuntimeLocked(newRuntime) }

    private fun installRuntimeLocked(newRuntime: AppActorRuntimeState): AppActorRuntimeState {
        fallbackOfferingsDTO?.let(newRuntime.offeringsManager::setFallbackOfferings)
        val callbacks = preconfiguredCallbacks
        val sessionId = newRuntime.sessionId
        newRuntime.paymentProcessor.onDeferredPurchaseResolved = callbacks.onDeferredPurchaseResolved?.let { callback ->
            { productId, customerInfo ->
                deliverOnMainIfCurrent(sessionId) {
                    callback(productId, customerInfo)
                }
            }
        }
        return newRuntime.copy(
            onCustomerInfoChanged = callbacks.onCustomerInfoChanged,
            onReceiptPipelineEvent = callbacks.onReceiptPipelineEvent,
            onDeferredPurchaseResolved = callbacks.onDeferredPurchaseResolved,
            // A new listener hasn't had any info yet.
            notifiedCustomerInfo = newRuntime.notifiedCustomerInfo
                .takeIf { callbacks.onCustomerInfoChanged === newRuntime.onCustomerInfoChanged },
        ).also { runtime = it }
    }

    /**
     * Flushes the outgoing user's attribute writes before an identity change. As on iOS, they
     * must not block the switch, nor must a flush of them that is already running.
     */
    private suspend fun flushOutgoingUserAttributes(
        currentRuntime: AppActorRuntimeState,
        appUserId: String,
    ) {
        flushAttributesBestEffort("before the identity change") {
            withTimeoutOrNull(RECEIPT_FLUSH_TIMEOUT_MS) {
                currentRuntime.attributesManager.flushPending(appUserId, waitForRunningFlush = false)
            }
        }
    }

    /** Runs an attribute flush whose failure only leaves the writes queued for a later flush. */
    private suspend fun flushAttributesBestEffort(
        occasion: String,
        flush: suspend () -> Unit,
    ) {
        try {
            flush()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.warn("Attribute flush $occasion failed; the writes stay queued: ${throwable.message}")
        }
    }

    private suspend fun setReservedString(
        key: String,
        value: String?,
    ) {
        executeWrite { snapshot ->
            snapshot.runtime.attributesManager.setReservedString(
                appUserId = snapshot.appUserId,
                key = key,
                value = value,
            )
        }
    }

    private suspend fun syncLifecyclePurchasesOnForeground(runtimeState: AppActorRuntimeState) {
        val snapshot = captureOperationSnapshot(
            resolveAppUserId = true,
            awaitBootstrapCompletion = false,
        )
        if (snapshot.runtime.sessionId != runtimeState.sessionId) return
        val synced = snapshot.runtime.paymentProcessor.syncLifecyclePurchases(
            isLaunch = false,
            appUserIdOverride = snapshot.appUserId,
        ) ?: return
        if (persistCustomerInfoIfCurrent(snapshot, synced)) {
            publishCustomerInfoIfCurrent(
                snapshot = snapshot,
                info = synced,
                source = AppActorDiagnosticsDataSource.Network,
            )
        }
    }

    private suspend fun refreshCustomerInfoOnForeground(runtimeState: AppActorRuntimeState) {
        executeGuardedRead(resolveAppUserId = true) { snapshot ->
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@executeGuardedRead null
            }
            if (snapshot.runtime.customerManager.isCustomerCacheFresh(snapshot.appUserId)) {
                return@executeGuardedRead null
            }
            val info = snapshot.runtime.customerManager.getCustomerInfo(
                appUserId = snapshot.appUserId,
            )
            if (persistCustomerInfoIfCurrent(snapshot, info)) {
                publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = info,
                    source = snapshot.runtime.customerManager.lastLoadSource(),
                )
            }
            info
        }
    }

    private suspend fun awaitStartupIfNeeded(currentRuntime: AppActorRuntimeState) {
        startupCoordinator.awaitStartupIfNeeded(currentRuntime)
    }

    private fun scheduleAutomaticProfileContextSyncAfterIdentityTransition(
        runtimeState: AppActorRuntimeState,
        appUserId: String,
    ) {
        runtimeState.scope.launch {
            val shouldSync = synchronized(this@AppActor) {
                runtime?.sessionId == runtimeState.sessionId &&
                    runtimeState.identityStore.currentAppUserId == appUserId
            }
            if (!shouldSync) return@launch

            try {
                runtimeState.attributesManager.collectAutomaticProfileContext(appUserId)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) {
                    AppActorLogger.debug("Automatic profile context sync was cancelled after identity transition.")
                    return@launch
                }
                AppActorLogger.warn(
                    "Automatic profile context sync failed after identity transition; continuing without blocking identity transition."
                )
            }
        }
    }

    private suspend fun handlePurchaseResult(
        snapshot: AppActorOperationSnapshot,
        result: AppActorPurchaseResult,
    ) {
        when (result) {
            is AppActorPurchaseResult.Success -> {
                if (persistCustomerInfoIfCurrent(snapshot, result.customerInfo)) {
                    publishCustomerInfoIfCurrent(
                        snapshot = snapshot,
                        info = result.customerInfo,
                        source = AppActorDiagnosticsDataSource.Network,
                    )
                }
            }

            is AppActorPurchaseResult.Queued -> {
                val info = result.customerInfo ?: return
                if (info != AppActorCustomerInfo.empty && persistCustomerInfoIfCurrent(snapshot, info)) {
                    publishCustomerInfoIfCurrent(
                        snapshot = snapshot,
                        info = info,
                        source = AppActorDiagnosticsDataSource.Offline,
                    )
                }
            }

            AppActorPurchaseResult.Pending, AppActorPurchaseResult.Cancelled -> Unit
        }
    }

    private fun publishCustomerInfoLocked(
        currentRuntime: AppActorRuntimeState,
        info: AppActorCustomerInfo,
        source: AppActorDiagnosticsDataSource? = null,
    ): ((AppActorCustomerInfo) -> Unit)? {
        return synchronized(this) {
            val latestRuntime = runtime
            if (latestRuntime?.sessionId != currentRuntime.sessionId) {
                return@synchronized null
            }
            // A 304 refresh brings the same info with only a new requestId. As on iOS that is no
            // change: the flow keeps its value, and a listener that has already been called with
            // this info isn't called again; one that re-fetches would otherwise loop.
            val unchanged = latestRuntime.lastCustomerInfo.isSameInfoAs(info)
            // Recorded only for a listener that is there to be called.
            val listener = latestRuntime.onCustomerInfoChanged
                ?.takeUnless { latestRuntime.notifiedCustomerInfo?.isSameInfoAs(info) == true }
            runtime = latestRuntime.copy(
                lastCustomerInfo = if (unchanged) latestRuntime.lastCustomerInfo else info,
                lastCustomerInfoSource = source ?: latestRuntime.lastCustomerInfoSource,
                notifiedCustomerInfo = if (listener != null) info else latestRuntime.notifiedCustomerInfo,
            )
            if (!unchanged) {
                customerInfoStateFlow.value = info
            }
            listener
        }
    }

    private fun AppActorCustomerInfo.isSameInfoAs(other: AppActorCustomerInfo): Boolean =
        copy(requestId = other.requestId) == other

    private fun publishReceiptPipelineEvent(
        runtimeSessionId: Long,
        event: AppActorReceiptPipelineEvent,
    ) {
        val (callback, platformInfo) = synchronized(this) {
            val currentRuntime = runtime ?: return
            if (currentRuntime.sessionId != runtimeSessionId) {
                return
            }
            currentRuntime.onReceiptPipelineEvent to currentRuntime.configuration.options.platformInfo
        }
        deliverOnMainIfCurrent(runtimeSessionId) {
            callback?.invoke(event)
        }
        emitDebugEvent(
            runtimeSessionId = runtimeSessionId,
            category = AppActorDebugCategory.ReceiptPipeline,
            level = com.appactor.android.models.AppActorLogLevel.Debug,
            name = "receipt_pipeline_event",
            message = "Receipt pipeline event emitted.",
            requestId = (event as? AppActorReceiptPipelineEvent.PostedOk)?.requestId,
            attributes = platformDebugAttributes(platformInfo),
        )
    }

    private fun requireConfiguredRuntime(): AppActorRuntimeState {
        return currentRuntimeSnapshot() ?: throw AppActorError.NotConfigured
    }

    private fun currentRuntimeSnapshot(): AppActorRuntimeState? = synchronized(this) { runtime }

    internal suspend fun awaitBootstrapForTests() {
        val currentRuntime = currentRuntimeSnapshot() ?: return
        awaitStartupIfNeeded(currentRuntime)
    }

    private fun cancelStartupBeforeTransition() {
        currentRuntimeSnapshot()?.bootstrapCompletionJob?.cancel()
    }

    private suspend fun captureOperationSnapshot(
        resolveAppUserId: Boolean,
        awaitBootstrapCompletion: Boolean = false,
    ): AppActorOperationSnapshot {
        val currentRuntime = currentRuntimeSnapshot()
        if (awaitBootstrapCompletion && currentRuntime != null) {
            awaitStartupIfNeeded(currentRuntime)
        }
        return transitionMutex.withLock {
            val latestRuntime = requireConfiguredRuntime()
            AppActorOperationSnapshot(
                runtime = latestRuntime,
                epoch = identityEpoch,
                appUserId = if (resolveAppUserId) {
                    latestRuntime.identityStore.currentAppUserId ?: latestRuntime.identityStore.ensureAppUserId()
                } else {
                    latestRuntime.identityStore.currentAppUserId.orEmpty()
                },
            )
        }
    }

    private suspend fun <T> executeGuardedRead(
        resolveAppUserId: Boolean,
        operation: suspend (AppActorOperationSnapshot) -> T,
    ): T {
        var attempts = 0
        while (true) {
            val snapshot = captureOperationSnapshot(resolveAppUserId)
            val result = try {
                withContext(Dispatchers.IO) { operation(snapshot) }
            } catch (throwable: Throwable) {
                // A caller cancelled itself is not re-run; a stale snapshot is retried only for
                // callers still active.
                currentCoroutineContext().ensureActive()
                val snapshotStillCurrent = isSnapshotCurrent(snapshot)
                if (attempts == 0 && !snapshotStillCurrent) {
                    attempts += 1
                    continue
                }
                if (!snapshotStillCurrent) {
                    throw AppActorError.Network(
                        description = "State changed while performing the operation. Please retry.",
                    )
                }
                throwIfCancellation(throwable)
                throw throwable.toPublicAppActorError()
            }
            if (isSnapshotCurrent(snapshot)) {
                return result
            }
            if (attempts > 0) {
                throw AppActorError.Network(
                    description = "State changed while performing the operation. Please retry.",
                )
            }
            attempts += 1
        }
    }

    // A write goes to the user current when it starts. Unlike a read it is never re-run after an
    // identity change, which would copy that user's data onto the next one.
    private suspend fun <T> executeWrite(operation: suspend (AppActorOperationSnapshot) -> T): T {
        val snapshot = captureOperationSnapshot(resolveAppUserId = true)
        return withContext(Dispatchers.IO) { operation(snapshot) }
    }

    // A restore or sync is a write, as on iOS: re-run, it would post the purchases for the next
    // user, whom the backend merges into their owner, undoing a logOut.
    private suspend fun <T> executeStoreSync(operation: suspend (AppActorOperationSnapshot) -> T): T =
        executeWrite { snapshot ->
            throwingPublicErrors("AppActor request failed.") {
                try {
                    operation(snapshot)
                } catch (throwable: Throwable) {
                    // A caller cancelled itself is not mapped. A reset() that cut the call short,
                    // ending its Play or backend work with a cancellation or a shut-down error, is
                    // NotConfigured.
                    currentCoroutineContext().ensureActive()
                    if (currentRuntimeSnapshot()?.sessionId != snapshot.runtime.sessionId) {
                        throw AppActorError.NotConfigured
                    }
                    throw throwable
                }
            }
        }

    /**
     * Runs [block], turning what it throws into a public [AppActorError], as the Bridge and the
     * plugin already do; the SDK's internal exception types never reach the app.
     */
    private inline fun <T> throwingPublicErrors(defaultMessage: String, block: () -> T): T {
        return try {
            block()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            throw throwable.toPublicAppActorError(defaultMessage)
        }
    }

    /** An identity transition, under transitionMutex, whose failure reaches the app as a public error. */
    private suspend fun <T> lockedTransition(defaultMessage: String, block: suspend () -> T): T =
        throwingPublicErrors(defaultMessage) {
            transitionMutex.withLock { withContext(Dispatchers.IO) { block() } }
        }

    private suspend fun isSnapshotCurrent(snapshot: AppActorOperationSnapshot): Boolean {
        return transitionMutex.withLock { runtimeIfCurrentLocked(snapshot) != null }
    }

    private suspend fun persistCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
    ): Boolean {
        return transitionMutex.withLock {
            val currentRuntime = runtimeIfCurrentLocked(snapshot)?.takeIf { it.ownsCustomerInfo(info) }
                ?: return@withLock false
            persistCustomerInfoLocked(currentRuntime, info)
            true
        }
    }

    // Customer info never moves the identity: logIn, identify and canonical-id adoption set it
    // before their info arrives here.
    private fun persistCustomerInfoLocked(
        currentRuntime: AppActorRuntimeState,
        info: AppActorCustomerInfo,
    ) {
        currentRuntime.identityStore.setLastRequestId(info.requestId)
    }

    private fun runtimeIfCurrentLocked(snapshot: AppActorOperationSnapshot): AppActorRuntimeState? =
        runtime?.takeIf { it.sessionId == snapshot.runtime.sessionId && identityEpoch == snapshot.epoch }

    // A drain or sync also finishes purchases other users left queued; their customer info must
    // not reach this user's session.
    private fun AppActorRuntimeState.ownsCustomerInfo(info: AppActorCustomerInfo): Boolean {
        val infoAppUserId = info.appUserId?.takeIf { it.isNotBlank() } ?: return true
        return infoAppUserId == identityStore.currentAppUserId
    }

    private suspend fun publishCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
        source: AppActorDiagnosticsDataSource? = null,
        guard: (AppActorRuntimeState) -> Boolean = { true },
    ): Boolean {
        val callback = transitionMutex.withLock {
            val currentRuntime = runtimeIfCurrentLocked(snapshot)?.takeIf { it.ownsCustomerInfo(info) }
                ?: return@withLock null
            if (!guard(currentRuntime)) {
                return@withLock null
            }
            publishCustomerInfoLocked(currentRuntime, info, source)
        }
        deliverOnMainIfCurrent(snapshot.runtime.sessionId, snapshot.epoch) {
            callback?.invoke(info)
        }
        return callback != null
    }

    private suspend fun publishPurchaseUpdateIfCurrent(
        runtimeSessionId: Long,
        result: AppActorPurchaseUpdateProcessingResult,
        source: AppActorDiagnosticsDataSource = AppActorDiagnosticsDataSource.Network,
    ): Boolean {
        val callbackAndInfo = transitionMutex.withLock {
            val currentRuntime = runtime ?: return@withLock null
            if (currentRuntime.sessionId != runtimeSessionId) {
                return@withLock null
            }
            purchaseUpdatePublishCallbackIfCurrentLocked(currentRuntime, result, source)
        } ?: return false
        val (callback, info, epoch) = callbackAndInfo
        deliverOnMainIfCurrent(runtimeSessionId, epoch) {
            callback?.invoke(info)
        }
        return callback != null
    }

    /**
     * Publishes what a background drain (the foreground or retry-wake one) got back for the current
     * user. It seeds the customer cache, so the next refresh would wait for that to go stale.
     */
    private suspend fun publishDrainedCustomerInfo(
        runtimeSessionId: Long,
        info: AppActorCustomerInfo?,
    ) {
        val appUserId = info?.appUserId ?: return
        publishPurchaseUpdateIfCurrent(
            runtimeSessionId = runtimeSessionId,
            result = AppActorPurchaseUpdateProcessingResult(customerInfo = info, appUserId = appUserId),
        )
    }

    private fun purchaseUpdatePublishCallbackIfCurrentLocked(
        currentRuntime: AppActorRuntimeState,
        result: AppActorPurchaseUpdateProcessingResult,
        source: AppActorDiagnosticsDataSource = AppActorDiagnosticsDataSource.Network,
    ): Triple<((AppActorCustomerInfo) -> Unit)?, AppActorCustomerInfo, Long>? {
        val info = result.customerInfo ?: return null
        val currentAppUserId = currentRuntime.identityStore.currentAppUserId
            ?: return null
        val infoAppUserId = info.appUserId?.takeIf { it.isNotBlank() }
        if (currentAppUserId != result.appUserId || (infoAppUserId != null && infoAppUserId != result.appUserId)) {
            return null
        }
        persistCustomerInfoLocked(currentRuntime, info)
        return Triple(publishCustomerInfoLocked(currentRuntime, info, source), info, identityEpoch)
    }

    private suspend fun persistLastRequestIdIfCurrent(
        snapshot: AppActorOperationSnapshot,
        requestId: String?,
    ): Boolean {
        return transitionMutex.withLock {
            val currentRuntime = runtimeIfCurrentLocked(snapshot) ?: return@withLock false
            currentRuntime.identityStore.setLastRequestId(requestId)
            true
        }
    }


    private fun bumpIdentityEpochLocked(): Long {
        identityEpoch += 1
        // A delivery queued before the change is dropped, so the listener is owed the next info.
        synchronized(this) {
            runtime = runtime?.copy(notifiedCustomerInfo = null)
        }
        return identityEpoch
    }

    private fun nextRuntimeSessionId(): Long = synchronized(this) {
        val sessionId = nextRuntimeSessionId
        nextRuntimeSessionId += 1
        sessionId
    }

    private suspend fun persistOfferingsSource(
        runtimeSessionId: Long,
        source: AppActorDiagnosticsDataSource?,
    ) {
        transitionMutex.withLock {
            // Under the lock the listener setters take too, so neither write loses the other.
            synchronized(this) {
                val currentRuntime = runtime ?: return@withLock
                if (currentRuntime.sessionId != runtimeSessionId) {
                    return@withLock
                }
                runtime = currentRuntime.copy(
                    lastOfferingsSource = source ?: currentRuntime.lastOfferingsSource,
                )
            }
        }
    }

    private suspend fun persistRemoteConfigSource(
        snapshot: AppActorOperationSnapshot,
        source: AppActorDiagnosticsDataSource?,
    ) {
        transitionMutex.withLock {
            synchronized(this) {
                val currentRuntime = runtimeIfCurrentLocked(snapshot) ?: return@withLock
                runtime = currentRuntime.copy(
                    lastRemoteConfigSource = source ?: currentRuntime.lastRemoteConfigSource,
                )
            }
        }
    }

    internal fun deliverOnMain(block: () -> Unit) {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || mainLooper.thread === Thread.currentThread()) {
            block()
        } else {
            Handler(mainLooper).post(block)
        }
    }

    internal fun deliverOnMainIfCurrent(
        runtimeSessionId: Long,
        expectedEpoch: Long? = null,
        block: () -> Unit,
    ) {
        deliverOnMain {
            val isCurrent = synchronized(this) {
                val currentRuntime = runtime ?: return@synchronized false
                currentRuntime.sessionId == runtimeSessionId &&
                    (expectedEpoch == null || identityEpoch == expectedEpoch)
            }
            if (!isCurrent) {
                return@deliverOnMain
            }
            block()
        }
    }

    private fun emitDebugEvent(
        runtimeSessionId: Long,
        category: AppActorDebugCategory,
        level: com.appactor.android.models.AppActorLogLevel,
        name: String,
        message: String,
        requestId: String? = null,
        attributes: Map<String, String> = emptyMap(),
    ) {
        val formattedMessage = synchronized(this) {
            val currentRuntime = runtime ?: return
            if (currentRuntime.sessionId != runtimeSessionId) {
                return
            }
            buildDebugEventMessage(
                name = name,
                message = message,
                requestId = requestId,
                attributes = attributes,
            )
        }
        AppActorLogger.log(
            level = level,
            category = category.name,
            message = formattedMessage,
        )
    }

    private fun buildDebugEventMessage(
        name: String,
        message: String,
        requestId: String?,
        attributes: Map<String, String>,
    ): String {
        return buildString {
            append(name)
            append(": ")
            append(message)
            requestId?.takeIf { it.isNotBlank() }?.let {
                append(" requestId=")
                append(it)
            }
            if (attributes.isNotEmpty()) {
                append(" attributes=")
                append(
                    attributes.entries.joinToString(",") { (key, value) ->
                        "$key=${redactDebugAttribute(key, value)}"
                    }
                )
            }
        }
    }

    private fun redactDebugAttribute(key: String, value: String): String {
        return if (key.contains("user_id", ignoreCase = true)) {
            "<redacted>"
        } else {
            value
        }
    }

    private fun platformDebugAttributes(platformInfo: AppActorPlatformInfo?): Map<String, String> {
        return debugAttributes(
            "platform_flavor" to platformInfo?.flavor,
            "platform_version" to platformInfo?.version,
        )
    }
}

private fun currentAppVersion(context: Context): String? {
    return runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()
}

// Experiments answer 400 to anything but an alpha-2 code, so a region like "419" is left out.
private fun currentCountryCode(): String? {
    return runCatching { normalizeAlpha2Country(java.util.Locale.getDefault().country) }.getOrNull()
}

private fun Throwable.toPublicAppActorError(
    defaultMessage: String = "AppActor request failed.",
): AppActorError {
    return when (this) {
        is AppActorError -> this
        is AppActorBackendException.Network -> AppActorError.Network(description, throwable)
        is AppActorBackendException.Decoding -> AppActorError.Unknown(description, throwable)
        is AppActorBackendException.Signature -> when (result) {
            AppActorResponseSignatureVerifier.VerificationResult.SignatureMissing ->
                AppActorError.SignatureMissing(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange ->
                AppActorError.SignatureTimestampOutOfRange(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.NonceMismatch ->
                AppActorError.NonceMismatch(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateCertInvalid ->
                AppActorError.IntermediateCertInvalid(message ?: defaultMessage, this)
            AppActorResponseSignatureVerifier.VerificationResult.IntermediateKeyExpired ->
                AppActorError.IntermediateKeyExpired(message ?: defaultMessage, this)
            else -> AppActorError.SignatureVerificationFailed(message ?: defaultMessage, this)
        }
        is AppActorBackendException.CustomerNotFound -> AppActorError.CustomerNotFound(
            appUserId = appUserId,
            description = message ?: defaultMessage,
            requestId = requestId,
        )
        is AppActorBackendException.Http -> {
            if (statusCode >= 500 || statusCode == 429) {
                AppActorError.Server(
                    description = message ?: defaultMessage,
                    statusCode = statusCode,
                    scope = error?.scope,
                    retryAfterSeconds = retryAfterSeconds,
                    throwable = this,
                )
            } else {
                AppActorError.Unknown(message ?: defaultMessage, this)
            }
        }

        is IllegalArgumentException -> AppActorError.InvalidConfiguration(message ?: defaultMessage)
        else -> AppActorError.Unknown(message ?: defaultMessage, this)
    }
}
