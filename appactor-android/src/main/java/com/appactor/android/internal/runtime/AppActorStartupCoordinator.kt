package com.appactor.android.internal.runtime

import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorDebugCategory
import com.appactor.android.models.AppActorDiagnosticsDataSource
import com.appactor.android.models.AppActorLogLevel
import com.appactor.android.pipeline.AppActorPurchaseUpdateProcessingResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal interface AppActorStartupCoordinatorHost {
    suspend fun captureOperationSnapshot(
        resolveAppUserId: Boolean,
        awaitBootstrapCompletion: Boolean,
    ): AppActorOperationSnapshot

    suspend fun syncCurrentPurchases(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo?

    suspend fun retryDeadLetteredItems(snapshot: AppActorOperationSnapshot): AppActorCustomerInfo?

    suspend fun prefetchOfferings(runtimeState: AppActorRuntimeState): AppActorDiagnosticsDataSource?

    suspend fun fetchCustomerInfo(
        snapshot: AppActorOperationSnapshot,
    ): Pair<AppActorCustomerInfo, AppActorDiagnosticsDataSource?>

    suspend fun persistCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
    ): Boolean

    suspend fun publishCustomerInfoIfCurrent(
        snapshot: AppActorOperationSnapshot,
        info: AppActorCustomerInfo,
        source: AppActorDiagnosticsDataSource? = null,
    ): Boolean

    suspend fun seedOfflineCustomerInfoIfEmpty(
        snapshot: AppActorOperationSnapshot,
    ): Boolean

    suspend fun persistOfferingsSource(
        runtimeSessionId: Long,
        source: AppActorDiagnosticsDataSource?,
    )

    suspend fun processPurchaseUpdates(
        runtimeState: AppActorRuntimeState,
        purchases: List<AppActorStorePurchase>,
    ): AppActorPurchaseUpdateProcessingResult?

    suspend fun publishPurchaseUpdateIfCurrent(
        runtimeState: AppActorRuntimeState,
        result: AppActorPurchaseUpdateProcessingResult,
    ): Boolean

    fun deliverOnMain(block: () -> Unit)

    fun emitDebugEvent(
        runtimeSessionId: Long,
        category: AppActorDebugCategory,
        level: AppActorLogLevel,
        name: String,
        message: String,
        requestId: String? = null,
        attributes: Map<String, String> = emptyMap(),
    )
}

internal class AppActorStartupCoordinator(
    private val host: AppActorStartupCoordinatorHost,
) {

    fun start(runtimeState: AppActorRuntimeState): AppActorStartupHandles {
        runtimeState.scope.launch {
            warmStoreState(runtimeState)
        }

        val bootstrapCompletionJob = runtimeState.scope.launch {
            if (runtimeState.configuration.options.shouldStartBootstrap()) {
                runDeferredBootstrapPhases(runtimeState)
            }
        }

        val purchaseUpdates = runtimeState.storeAdapter.purchaseUpdates()
        val purchaseUpdatesJob = runtimeState.scope.launch {
            purchaseUpdates.collect { purchases ->
                runCatching {
                    host.processPurchaseUpdates(runtimeState, purchases)
                }.onSuccess { updatedCustomer ->
                    if (updatedCustomer?.customerInfo != null) {
                        host.publishPurchaseUpdateIfCurrent(
                            runtimeState = runtimeState,
                            result = updatedCustomer,
                        )
                    }
                }.onFailure { throwable ->
                    throwIfCancellation(throwable)
                    AppActorLogger.debug("Purchase update processing failed: ${throwable.message}")
                    host.emitDebugEvent(
                        runtimeSessionId = runtimeState.sessionId,
                        category = AppActorDebugCategory.Purchase,
                        level = AppActorLogLevel.Warn,
                        name = "purchase_update_failed",
                        message = "Purchase update processing failed.",
                        attributes = debugAttributes("reason" to throwable.message),
                    )
                }
            }
        }

        return AppActorStartupHandles(
            bootstrapCompletionJob = bootstrapCompletionJob,
            purchaseUpdatesJob = purchaseUpdatesJob,
        )
    }

    suspend fun awaitStartupIfNeeded(currentRuntime: AppActorRuntimeState) {
        awaitBootstrapCompletionIfNeeded(currentRuntime.bootstrapCompletionJob)
    }

    private suspend fun runDeferredBootstrapPhases(runtimeState: AppActorRuntimeState) {
        // Match iOS bootstrap: start offerings and experiments warmup in the background, then
        // continue purchase reconciliation and customer refresh without waiting for them.
        runtimeState.scope.launch {
            runStartupOfferingsFetch(runtimeState)
            runStartupExperimentsFetch(runtimeState)
        }
        runtimeState.scope.launch {
            runtimeState.identityStore.currentAppUserId?.let { runtimeState.experimentManager.drainExposures(it) }
        }
        runStartupProfileContextSync(runtimeState)
        runStartupPurchaseSync(runtimeState)
        runStartupDeadLetterRetry(runtimeState)
        runStartupOfflineSeed(runtimeState)
        runStartupCustomerRefresh(runtimeState)
    }

    private suspend fun runStartupExperimentsFetch(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "experiments", AppActorDebugCategory.Network) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            snapshot.runtime.experimentManager.refreshIfNeededForOfferingOverride(snapshot.appUserId)
        }
    }

    private suspend fun timedPhase(
        runtimeState: AppActorRuntimeState,
        phaseName: String,
        failCategory: AppActorDebugCategory,
        block: suspend () -> Unit,
    ) {
        val startNanos = System.nanoTime()
        try {
            block()
        } catch (throwable: Throwable) {
            throwIfCancellation(throwable)
            AppActorLogger.debug("Startup $phaseName failed: ${throwable.message}")
            host.emitDebugEvent(
                runtimeSessionId = runtimeState.sessionId,
                category = failCategory,
                level = AppActorLogLevel.Warn,
                name = "startup_${phaseName}_failed",
                message = "Startup $phaseName failed.",
                attributes = debugAttributes("reason" to throwable.message),
            )
        } finally {
            host.emitDebugEvent(
                runtimeSessionId = runtimeState.sessionId,
                category = AppActorDebugCategory.Lifecycle,
                level = AppActorLogLevel.Info,
                name = "startup_phase_$phaseName",
                message = "Startup $phaseName completed.",
                attributes = debugAttributes("duration_ms" to elapsedMs(startNanos).toString()),
            )
        }
    }

    private suspend fun runStartupOfferingsFetch(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "offerings", AppActorDebugCategory.Network) {
            val source = host.prefetchOfferings(runtimeState)
            host.persistOfferingsSource(runtimeState.sessionId, source)
        }
    }

    private suspend fun runStartupProfileContextSync(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "profile_context", AppActorDebugCategory.Network) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            snapshot.runtime.attributesManager.prepareForReceipt(snapshot.appUserId)
        }
    }

    private suspend fun runStartupPurchaseSync(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "purchase_sync", AppActorDebugCategory.Purchase) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            val synced = host.syncCurrentPurchases(snapshot) ?: return@timedPhase
            if (host.persistCustomerInfoIfCurrent(snapshot, synced)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = synced,
                    source = AppActorDiagnosticsDataSource.Network,
                )
            }
        }
    }

    private suspend fun runStartupDeadLetterRetry(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "dead_letter_retry", AppActorDebugCategory.Purchase) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            val retried = host.retryDeadLetteredItems(snapshot) ?: return@timedPhase
            if (host.persistCustomerInfoIfCurrent(snapshot, retried)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = retried,
                    source = AppActorDiagnosticsDataSource.Network,
                )
            }
        }
    }

    private suspend fun runStartupOfflineSeed(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "offline_seed", AppActorDebugCategory.Purchase) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            host.seedOfflineCustomerInfoIfEmpty(snapshot)
        }
    }

    private suspend fun runStartupCustomerRefresh(runtimeState: AppActorRuntimeState) {
        timedPhase(runtimeState, "customer_refresh", AppActorDebugCategory.Network) {
            val snapshot = host.captureOperationSnapshot(
                resolveAppUserId = true,
                awaitBootstrapCompletion = false,
            )
            if (snapshot.runtime.sessionId != runtimeState.sessionId) {
                return@timedPhase
            }
            if (runtimeState.canSkipCustomerPoll(snapshot.appUserId)) return@timedPhase
            val (info, source) = host.fetchCustomerInfo(snapshot)
            if (host.persistCustomerInfoIfCurrent(snapshot, info)) {
                host.publishCustomerInfoIfCurrent(
                    snapshot = snapshot,
                    info = info,
                    source = source,
                )
            }
        }
    }

    private suspend fun warmStoreState(runtimeState: AppActorRuntimeState) {
        val startNanos = System.nanoTime()
        runCatching { runtimeState.storeAdapter.connect() }
            .onSuccess {
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Billing,
                    level = AppActorLogLevel.Info,
                    name = "billing_connected",
                    message = "Billing store state warmed.",
                    attributes = debugAttributes(
                        "capabilities" to runtimeState.storeAdapter.currentCapabilities().joinToString(",") { it.name },
                        "storefront" to runtimeState.storeAdapter.currentStorefront()?.countryCode,
                        "duration_ms" to elapsedMs(startNanos).toString(),
                    ),
                )
            }
            .onFailure { throwable ->
                throwIfCancellation(throwable)
                AppActorLogger.debug("Initial billing warmup failed: ${throwable.message}")
                host.emitDebugEvent(
                    runtimeSessionId = runtimeState.sessionId,
                    category = AppActorDebugCategory.Billing,
                    level = AppActorLogLevel.Warn,
                    name = "billing_warmup_failed",
                    message = "Initial billing warmup failed.",
                    attributes = debugAttributes(
                        "reason" to throwable.message,
                        "duration_ms" to elapsedMs(startNanos).toString(),
                    ),
                )
            }
    }

    private suspend fun awaitBootstrapCompletionIfNeeded(bootstrapCompletionJob: Job?) {
        awaitJobIfNeeded(bootstrapCompletionJob)
    }

    private suspend fun awaitJobIfNeeded(job: Job?) {
        if (job == null) {
            return
        }
        if (currentCoroutineContext()[Job] !== job) {
            job.join()
        }
    }

    private fun elapsedMs(startNanos: Long): Long =
        maxOf(0L, (System.nanoTime() - startNanos) / 1_000_000)

}

internal fun AppActorRuntimeState.canSkipCustomerPoll(appUserId: String): Boolean =
    receiptQueueStore.pendingCount() == 0 && receiptQueueStore.deadLetteredCount() == 0 &&
        customerManager.isCustomerCacheFresh(appUserId)
