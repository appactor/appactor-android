package com.appactor.android.api

import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.client.AppActorExperimentStickyAction
import com.appactor.android.backend.dto.AppActorCustomerDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentsEvaluateEnvelopeDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.cache.AppActorExperimentCacheStore
import com.appactor.android.cache.AppActorRemoteConfigsCacheStore
import com.appactor.android.internal.runtime.AppActorRuntimeState
import com.appactor.android.internal.runtime.createRuntimeState
import com.appactor.android.models.AppActorError
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class AppActorExperimentParityTests {
    private lateinit var runtime: AppActorRuntimeState

    @Before
    fun setUp() {
        resetApiTestState()
        // Install the real managers without starting a background evaluation.
        runtime = createRuntimeState(appUserId = "source")
        AppActor::class.java.getDeclaredField("runtime").apply {
            isAccessible = true
            set(AppActor, runtime)
        }
        mockkObject(runtime.backendClient)
    }

    @After
    fun tearDown() = runBlocking {
        AppActor.reset()
        unmockkObject(runtime.backendClient)
    }

    @Test
    fun manualExposureUsesCachedAssignmentWithoutEnrollingAndDeduplicatesBothOverloads() = runBlocking {
        val body = AppActorBackendJson.instance.decodeFromString<AppActorExperimentsEvaluateEnvelopeDTO>(
            """{"data":{"assignments":{"key":{
                "inExperiment":true,"assignedAt":"now","exposureToken":"proof",
                "experiment":{"id":"id","key":"key","exposureMode":"explicit","shouldReportExposure":true},
                "variant":{"id":"v","key":"v","payload":{}}
            }}}}""",
        )
        coEvery { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) } returns
            AppActorBackendHttpResponse(body, 200)
        coEvery { runtime.backendClient.postExperimentExposure(any(), any(), any()) } throws IOException("offline") andThen
            AppActorBackendHttpResponse(AppActorExperimentExposureEnvelopeDTO(accepted = true), 200)

        assertTrue(runCatching { AppActor.trackExposure(" ") }.exceptionOrNull() is AppActorError.InvalidConfiguration)
        assertFalse(AppActor.trackExposure("key"))
        val assignment = runtime.experimentManager.refresh("source").getValue("key")
        assertFalse(AppActor.trackExposure(assignment))
        assertTrue(AppActor.trackExposure("key"))
        runtime.experimentManager.drainExposures("source")
        assertFalse(AppActor.trackExposure(assignment))
        assertFalse(AppActor.trackExposure(assignment.copy(variantId = "control", isHoldout = true)))
        assertFalse(AppActor.trackExposure(assignment.copy(variantId = "auto", exposureMode = "assignment")))
        assertTrue(AppActor.trackExposure(assignment.copy(variantId = "other")))
        coVerify(exactly = 1) { runtime.backendClient.postExperimentsEvaluate(any(), any(), any(), any()) }
        coVerify(exactly = 3) { runtime.backendClient.postExperimentExposure("source", any(), any()) }
    }

    @Test
    fun loginClearsBothCachesAndPreservesTargetTokenUntilVerifiedClear() = runBlocking {
        val configs = AppActorRemoteConfigsCacheStore(runtime.eTagManager)
        val experiments = AppActorExperimentCacheStore(runtime.eTagManager)
        for (user in listOf("source", "target")) {
            configs.save(user, payload = "{}", eTag = null, verified = true)
            experiments.save(user, "{}", verified = true)
            runtime.experimentManager.adoptStickyToken(user, "token-$user", verified = true)
        }
        val login = AppActorBackendHttpResponse(
            AppActorLoginResponseDTO(appUserId = "target", customer = AppActorCustomerDTO()),
            200, signatureVerified = true,
        )
        coEvery { runtime.backendClient.login(any(), null) } returnsMany listOf(
            login.copy(experimentStickyToken = "legacy"),
            login.copy(experimentStickyToken = "updated", experimentStickyAction = AppActorExperimentStickyAction.Replace),
            login.copy(experimentStickyAction = AppActorExperimentStickyAction.Clear),
        )
        coEvery { runtime.backendClient.patchUserAttributes(any(), any()) } returns AppActorBackendHttpResponse(Unit, 204)
        AppActor.logIn("alias")
        for (user in listOf("source", "target")) {
            assertNull(configs.load(user))
            assertNull(experiments.load(user))
        }
        assertNull(runtime.experimentManager.stickyTokenFor("source"))
        assertEquals("token-target", runtime.experimentManager.stickyTokenFor("target"))
        AppActor.logIn("target")
        assertEquals("updated", runtime.experimentManager.stickyTokenFor("target"))
        AppActor.logIn("target")
        assertNull(runtime.experimentManager.stickyTokenFor("target"))
    }
}
