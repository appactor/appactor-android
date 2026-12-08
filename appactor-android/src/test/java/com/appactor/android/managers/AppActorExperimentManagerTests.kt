package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.dto.AppActorExperimentAssignmentResponseDTO
import com.appactor.android.backend.dto.AppActorExperimentDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureDataDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentTargetDTO
import com.appactor.android.backend.dto.AppActorExperimentVariantDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateDataDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorETagManager
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.models.AppActorExperimentTarget
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AppActorExperimentManagerTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences("appactor_experiment_exposures", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun mockClient(
        response: AppActorBackendHttpResponse<AppActorExperimentsEvaluateEnvelopeDTO>? = null,
        throwable: Throwable? = null,
    ): AppActorBackendClient {
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        when {
            throwable != null -> coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } throws throwable
            response != null -> coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } returns response
        }
        coEvery { mock.postExperimentExposure(any(), any()) } returns AppActorBackendHttpResponse(
            body = AppActorExperimentExposureEnvelopeDTO(data = AppActorExperimentExposureDataDTO(accepted = true)),
            statusCode = 200,
            requestId = "req_exp_exposure",
            signatureVerified = true,
        )
        return mock
    }

    @Test
    fun `experiment manager caches evaluated batch assignments and serves cached synchronously`() = runBlocking {
        val mock = mockClient(response = successBatchResponse())
        val manager = createManager(mock)

        val first = manager.getAssignment("paywall_copy", "user_android_123")
        val second = manager.getAssignment("paywall_copy", "user_android_123")
        val syncCached = manager.cached("paywall_copy", "user_android_123")

        assertEquals("variant_b", first?.variantKey)
        assertEquals("variant_b", second?.variantKey)
        assertEquals("variant_b", syncCached?.variantKey)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `experiment manager caches nil assignment for non-targeted experiments`() = runBlocking {
        val mock = mockClient(
            response = AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "paywall_copy" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = false,
                                reason = "not_targeted",
                            ),
                        ),
                    ),
                    requestId = "req_exp_nil",
                ),
                statusCode = 200,
                requestId = "req_exp_nil",
                signatureVerified = true,
            )
        )
        val manager = createManager(mock)

        val first = manager.getAssignment("paywall_copy", "user_android_123")
        val second = manager.getAssignment("paywall_copy", "user_android_123")

        assertNull(first)
        assertNull(second)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `experiment manager falls back to disk cache on network error`() = runBlocking {
        val cacheStore = createCacheStore("experiment-fallback")
        val seedMock = mockClient(response = successBatchResponse())
        val seededManager = createManager(seedMock, cacheStore = cacheStore)
        seededManager.getAssignment("paywall_copy", "user_android_A")

        val failMock = mockClient(throwable = IOException("offline"))
        val manager = createManager(failMock, cacheStore = cacheStore)
        val assignment = manager.getAssignment("paywall_copy", "user_android_A")

        assertTrue(assignment != null)
        assertEquals("variant_b", assignment?.variantKey)
        assertEquals("variant_b", manager.cached("paywall_copy", "user_android_A")?.variantKey)
    }

    @Test
    fun `cancelling the first caller does not fail another waiting on the same fetch`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        val manager = createManager(mock)

        val leader = async { manager.getAssignment("paywall_copy", "user_android_123") }
        started.await()
        val follower = async { manager.getAssignment("paywall_copy", "user_android_123") }
        yield()
        leader.cancel()
        unblock.complete(Unit)

        assertEquals("variant_b", withTimeout(5_000) { follower.await() }?.variantKey)
        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_123", any(), any()) }
    }

    @Test
    fun `a new user does not join the previous user's fetch`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate("appactor-anon-A", any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        coEvery { mock.postExperimentsEvaluate("user_android_B", any(), any()) } returns successBatchResponse()
        val manager = createManager(mock)
        val previous = async { manager.getAssignment("paywall_copy", "appactor-anon-A") }
        started.await()

        withTimeout(5_000) { manager.getAssignment("paywall_copy", "user_android_B") }
        unblock.complete(Unit)
        previous.await()

        coVerify(exactly = 1) { mock.postExperimentsEvaluate("user_android_B", any(), any()) }
    }

    @Test
    fun `an error with no cache fallback rejects failing user without corrupting prior user`() = runBlocking {
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate("user_android_A", any(), any()) } returns successBatchResponse()
        coEvery { mock.postExperimentsEvaluate("user_android_B", any(), any()) } throws
            AppActorBackendException.Http(statusCode = 400, signatureVerified = true)
        val manager = createManager(mock)
        manager.getAssignment("paywall_copy", "user_android_A")

        val bError = runCatching { manager.getAssignment("paywall_copy", "user_android_B") }.exceptionOrNull()
        assertTrue(bError != null)

        val aAgain = manager.getAssignment("paywall_copy", "user_android_A")
        assertEquals("variant_b", aAgain?.variantKey)
    }

    @Test
    fun `experiment clear cache cancels in flight request and prevents stale repopulation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val cacheStore = createCacheStore("experiment-clear-race")
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } coAnswers {
            started.complete(Unit)
            unblock.await()
            successBatchResponse()
        }
        val manager = createManager(mock, cacheStore = cacheStore)

        val failure = async {
            runCatching { manager.getAssignment("paywall_copy", "user_android_123") }.exceptionOrNull()
        }

        started.await()
        manager.clearCache("user_android_123")
        unblock.complete(Unit)

        assertTrue(failure.await() is CancellationException)
        assertNull(manager.cached("paywall_copy"))
        assertNull(cacheStore.load("user_android_123"))
    }

    @Test
    fun `experiment fallback does not leak another user's disk cache`() = runBlocking {
        val cacheStore = createCacheStore("experiment-cross-user")
        val seedMock = mockClient(response = successBatchResponse())
        val seededManager = createManager(seedMock, cacheStore = cacheStore)
        seededManager.getAssignment("paywall_copy", "user_android_A")

        val failMock = mockClient(throwable = IOException("offline"))
        val manager = createManager(failMock, cacheStore = cacheStore)
        val failure = runCatching {
            manager.getAssignment("paywall_copy", "user_android_B")
        }.exceptionOrNull()

        assertTrue(failure != null)
    }

    @Test
    fun `explicit exposure auto-reports once and manual logExposure dedups and skips holdout`() = runBlocking {
        val mock = mockClient(
            response = AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "explicit_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_explicit",
                                    key = "explicit_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_treat",
                                    key = "treatment",
                                    valueType = "string",
                                    payload = JsonPrimitive("hero"),
                                    target = AppActorExperimentTargetDTO(
                                        type = "offering",
                                        offeringId = "off_exp_test",
                                    ),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "holdout_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_holdout",
                                    key = "holdout_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_holdout",
                                    key = "holdout",
                                    valueType = "json",
                                    payload = kotlinx.serialization.json.JsonNull,
                                    isHoldout = true,
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "req_exp_eval",
                ),
                statusCode = 200,
                requestId = "req_exp_eval",
                signatureVerified = true,
            )
        )
        val manager = createManager(mock)

        val assigned = manager.getAssignment("explicit_exp", "user_exp_1")
        assertTrue(assigned?.target is AppActorExperimentTarget.Offering)
        assertEquals("off_exp_test", (assigned?.target as? AppActorExperimentTarget.Offering)?.offeringId)
        delay(50)
        // Calling manual logExposure after auto-report is deduplicated.
        manager.logExposure("explicit_exp", "user_exp_1")
        // Calling logExposure on holdout variant is skipped cleanly.
        manager.logExposure("holdout_exp", "user_exp_1")

        coVerify(exactly = 1) {
            mock.postExperimentExposure(
                "user_exp_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_explicit",
                    variantId = "var_treat",
                ),
            )
        }
        coVerify(exactly = 0) {
            mock.postExperimentExposure(
                "user_exp_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_holdout",
                    variantId = "var_holdout",
                ),
            )
        }
    }

    @Test
    fun `logExposure skips assignment-mode and non-reportable experiments and refreshes offering overrides after TTL`() = runBlocking {
        var nowMillis = 1_000_000L
        var evalCount = 0
        val mock = mockk<AppActorBackendClient>(relaxed = true)
        coEvery { mock.postExperimentExposure(any(), any()) } returns AppActorBackendHttpResponse(
            body = AppActorExperimentExposureEnvelopeDTO(
                data = AppActorExperimentExposureDataDTO(accepted = true),
                requestId = "req_exp_record",
            ),
            statusCode = 200,
            requestId = "req_exp_record",
            signatureVerified = true,
        )
        coEvery { mock.postExperimentsEvaluate(any(), any(), any()) } answers {
            evalCount += 1
            val explicitTarget = if (evalCount == 1) "off_ttl_1" else "off_ttl_2"
            AppActorBackendHttpResponse(
                body = AppActorExperimentsEvaluateEnvelopeDTO(
                    data = AppActorExperimentsEvaluateDataDTO(
                        assignments = mapOf(
                            "assignment_only_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_assign",
                                    key = "assignment_only_exp",
                                    exposureMode = null,
                                    shouldReportExposure = false,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_assign",
                                    key = "treat",
                                    valueType = "string",
                                    payload = JsonPrimitive("v"),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "explicit_not_reportable" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_rolled_out",
                                    key = "explicit_not_reportable",
                                    exposureMode = "explicit",
                                    shouldReportExposure = false,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_rolled_out",
                                    key = "treat",
                                    valueType = "string",
                                    payload = JsonPrimitive("v"),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                            "offering_exp" to AppActorExperimentAssignmentResponseDTO(
                                inExperiment = true,
                                experiment = AppActorExperimentDTO(
                                    id = "exp_offering",
                                    key = "offering_exp",
                                    exposureMode = "explicit",
                                    shouldReportExposure = true,
                                ),
                                variant = AppActorExperimentVariantDTO(
                                    id = "var_off_$evalCount",
                                    key = "treat_$evalCount",
                                    valueType = "string",
                                    payload = JsonPrimitive("hero"),
                                    target = AppActorExperimentTargetDTO(
                                        type = "offering",
                                        offeringId = explicitTarget,
                                    ),
                                ),
                                assignedAt = "2026-12-08T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "req_eval_$evalCount",
                ),
                statusCode = 200,
                requestId = "req_eval_$evalCount",
                signatureVerified = true,
            )
        }

        val manager = createManager(mock, dateProviderMillis = { nowMillis })

        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals("off_ttl_1", manager.activeOfferingOverrideId("user_ttl_1"))

        // logExposure on assignment-mode or shouldReportExposure=false experiments must be a no-op.
        manager.logExposure("assignment_only_exp", "user_ttl_1")
        manager.logExposure("explicit_not_reportable", "user_ttl_1")
        coVerify(exactly = 0) { mock.postExperimentExposure(any(), any()) }

        // Within 5m TTL, refreshIfNeededForOfferingOverride skips backend call.
        nowMillis += 60_000L
        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals(1, evalCount)

        // Offering override exposure auto-reports once for active explicit-exposure experiment.
        manager.reportOfferingOverrideExposureIfNeeded("user_ttl_1", "off_ttl_1")
        delay(50)
        manager.reportOfferingOverrideExposureIfNeeded("user_ttl_1", "off_ttl_1")
        delay(50)
        coVerify(exactly = 1) {
            mock.postExperimentExposure(
                "user_ttl_1",
                AppActorExperimentExposureRequestDTO(
                    experimentId = "exp_offering",
                    variantId = "var_off_1",
                ),
            )
        }

        // After 5m TTL expires, refreshIfNeededForOfferingOverride re-evaluates cleanly.
        nowMillis += 5 * 60_000L
        manager.refreshIfNeededForOfferingOverride("user_ttl_1")
        assertEquals(2, evalCount)
        assertEquals("off_ttl_2", manager.activeOfferingOverrideId("user_ttl_1"))
    }

    private fun successBatchResponse(): AppActorBackendHttpResponse<AppActorExperimentsEvaluateEnvelopeDTO> {
        return AppActorBackendHttpResponse(
            body = AppActorExperimentsEvaluateEnvelopeDTO(
                data = AppActorExperimentsEvaluateDataDTO(
                    assignments = mapOf("paywall_copy" to sampleAssignmentDto()),
                ),
                requestId = "req_exp_001",
            ),
            statusCode = 200,
            requestId = "req_exp_001",
            signatureVerified = true,
        )
    }

    private fun createManager(
        backendClient: AppActorBackendClient,
        cacheStore: AppActorExperimentCacheStore = createCacheStore("experiment-${UUID.randomUUID()}"),
        dateProviderMillis: () -> Long = { System.currentTimeMillis() },
    ): AppActorExperimentManager {
        return AppActorExperimentManager(
            backendClient = backendClient,
            cacheStore = cacheStore,
            appVersionProvider = { "1.0.0" },
            countryProvider = { "TR" },
            dateProviderMillis = dateProviderMillis,
            context = context,
        )
    }

    private fun createCacheStore(name: String): AppActorExperimentCacheStore {
        return AppActorExperimentCacheStore(
            AppActorETagManager(
                diskStore = AppActorCacheDiskStore(
                    context,
                    File(context.cacheDir, "tests/$name")
                ),
                responseVerificationEnabled = false,
            )
        )
    }

    private fun sampleAssignmentDto(): AppActorExperimentAssignmentResponseDTO {
        return AppActorExperimentAssignmentResponseDTO(
            inExperiment = true,
            experiment = AppActorExperimentDTO(
                id = "exp_001",
                key = "paywall_copy",
            ),
            variant = AppActorExperimentVariantDTO(
                id = "var_002",
                key = "variant_b",
                valueType = "string",
                payload = JsonPrimitive("new_copy"),
            ),
            assignedAt = "2026-03-14T12:00:00Z",
        )
    }
}
