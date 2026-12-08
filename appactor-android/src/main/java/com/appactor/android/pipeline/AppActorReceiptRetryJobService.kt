package com.appactor.android.pipeline

import android.app.job.JobParameters
import android.app.job.JobService
import com.appactor.android.api.AppActor
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.storage.AppActorReceiptQueuePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * OS-scheduled background retry service that wakes on any network connection to drain queued
 * Play receipts within Google Play's 3-day auto-refund window even across app process death.
 */
internal class AppActorReceiptRetryJobService : JobService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningJobs = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val job = serviceScope.launch {
            var needsReschedule = false
            try {
                needsReschedule = if (AppActor.isConfigured()) {
                    AppActor.drainPendingReceiptsForScheduler()
                } else {
                    AppActorAtomicJsonReceiptQueueStore(applicationContext)
                        .snapshot()
                        .any { it.phase != AppActorReceiptQueuePhase.DeadLettered }
                }
            } catch (throwable: Throwable) {
                AppActorLogger.warn("[RetryJobService] Receipt retry job failed: ${throwable.message}")
                needsReschedule = true
            } finally {
                runningJobs.remove(params.jobId)
                jobFinished(params, needsReschedule)
            }
        }
        runningJobs[params.jobId] = job
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJobs.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        runningJobs.values.forEach { it.cancel() }
        runningJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }
}
