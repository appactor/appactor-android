package com.appactor.android.backend

import com.appactor.android.backend.auth.AppActorAuthHeaderProvider
import com.appactor.android.internal.AppActorSDK
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorExperimentStickyHeader
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.client.toAppActorError
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorExperimentExposureRequestDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationIdentifierRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorPlatformInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class AppActorHttpBackendClientTests {

    @Test
    fun `identify retries on transient server failure and succeeds`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val currentAttempt = attempts.incrementAndGet()
                    if (currentAttempt == 1) {
                        response(
                            chain = chain,
                            code = 500,
                            body = """
                                {
                                  "requestId": "req_retry_500",
                                  "error": {
                                    "code": "INTERNAL_ERROR",
                                    "message": "temporary failure"
                                  }
                                }
                            """.trimIndent(),
                        )
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/identify_android_sample.json"),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals(2, attempts.get())
        assertEquals("user_android_123", result.body?.appUserId)
        assertFalse(result.signatureVerified)
    }

    @Test
    fun `identify enforces response signatures when required`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = true,
                requireResponseSignatures = true,
            ),
        )

        try {
            client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))
            throw AssertionError("Expected signature exception")
        } catch (error: AppActorBackendException.Signature) {
            assertEquals("req_android_identify_001", error.requestId)
            assertEquals("SignatureMissing", error.result.name)
        }
    }

    @Test
    fun `google receipt remains single attempt because queue owns retry policy`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(
                        chain = chain,
                        code = 500,
                        body = """
                            {
                              "requestId": "req_receipt_500",
                              "error": {
                                "code": "INTERNAL_ERROR",
                                "message": "temporary failure"
                              }
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        try {
            client.postGoogleReceipt(
                AppActorGoogleReceiptRequestDTO(
                    appUserId = "user_android_123",
                    packageName = "com.appactor.android",
                    environment = "production",
                    productId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    purchaseToken = "token_123",
                    purchaseTime = "1710000000000",
                    purchaseState = "PURCHASED",
                    sourceIntent = "purchase",
                    idempotencyKey = "google:purchase:token_123",
                )
            )
            throw AssertionError("Expected HTTP exception")
        } catch (error: AppActorBackendException.Http) {
            assertEquals(500, error.statusCode)
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `remote config client sends query params and decodes envelope`() = runBlocking {
        var capturedPath = ""
        var capturedQuery = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedPath = chain.request().url.encodedPath
                    capturedQuery = chain.request().url.encodedQuery.orEmpty()
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_remote_001",
                              "data": [
                                { "key": "has_rating", "value": true, "valueType": "boolean" }
                              ]
                            }
                        """.trimIndent(),
                        headers = mapOf("X-AppActor-Remote-Config-Requires-User-Context" to "false"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getRemoteConfigs(
            appUserId = "user_android_123",
            appVersion = "1.2.3",
            country = "TR",
            eTag = "\"etag_remote\"",
        )

        assertEquals("/v1/remote-config", capturedPath)
        assertTrue(capturedQuery.contains("app_user_id=user_android_123"))
        assertTrue(capturedQuery.contains("app_version=1.2.3"))
        assertTrue(capturedQuery.contains("country=TR"))
        assertEquals("has_rating", result.body?.data?.single()?.key)
        assertEquals(false, result.remoteConfigRequiresUserContext)
    }

    @Test
    fun `experiment client posts assignment route with query params`() = runBlocking {
        var capturedPath = ""
        var capturedQuery = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedPath = chain.request().url.encodedPath
                    capturedQuery = chain.request().url.encodedQuery.orEmpty()
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_exp_001",
                              "data": {
                                "inExperiment": true,
                                "experiment": { "id": "exp_001", "key": "paywall_copy" },
                                "variant": {
                                  "id": "var_001",
                                  "key": "variant_a",
                                  "valueType": "string",
                                  "payload": "new_copy"
                                },
                                "assignedAt": "2026-03-14T12:00:00Z"
                              }
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.postExperimentAssignment(
            experimentKey = "paywall_copy",
            appUserId = "user_android_123",
            appVersion = "1.2.3",
            country = "TR",
        )

        assertEquals("/v1/experiments/paywall_copy/assignments", capturedPath)
        assertTrue(capturedQuery.contains("app_user_id=user_android_123"))
        assertTrue(capturedQuery.contains("app_version=1.2.3"))
        assertTrue(capturedQuery.contains("country=TR"))
        assertTrue(result.body?.data?.inExperiment == true)
    }

    @Test
    fun `platform info headers are attached to backend requests`() = runBlocking {
        val unsafe = AppActorAuthHeaderProvider.userAgent("14\n", "ü".repeat(800), "id\r")
        assertTrue(unsafe.length <= 512 && unsafe.all { it in ' '..'~' })
        var capturedFlavor: String? = null
        var capturedVersion: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val ua = requireNotNull(chain.request().header("User-Agent"))
                    assertTrue(ua.startsWith("Dalvik/2.1.0 (Linux; U; Android "))
                    assertTrue(ua.endsWith("AppActor-Android/" + AppActorSDK.version))
                    assertEquals("3.0.0", chain.request().header("X-Platform-Version"))
                    capturedFlavor = chain.request().header("X-Platform-Flavor")
                    capturedVersion = chain.request().header("X-Platform-Flavor-Version")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
                platformInfo = AppActorPlatformInfo("flutter", "3.0.0"),
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals("flutter", capturedFlavor)
        assertEquals("3.0.0", capturedVersion)
    }

    @Test
    fun `offerings request does not include nonce header`() = runBlocking {
        var capturedNonce: String? = "UNSET"
        var capturedApiKeyBinding: String? = "UNSET"
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    capturedApiKeyBinding = chain.request().header("X-AppActor-Signature-Api-Key")
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_off_001",
                              "data": {
                                "offerings": [],
                                "currentOfferingId": null
                              }
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.getOfferings(eTag = null)

        assertNull("Offerings request should NOT include X-AppActor-Nonce", capturedNonce)
        // The salt payload signs the API key already.
        assertNull(capturedApiKeyBinding)
    }

    @Test
    fun `remote config request does not include nonce header`() = runBlocking {
        var capturedNonce: String? = "UNSET"
        var capturedSignatureTarget: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    capturedSignatureTarget = chain.request().header("X-AppActor-Signature-Target")
                    response(
                        chain = chain,
                        code = 200,
                        body = """
                            {
                              "requestId": "req_remote_nonce",
                              "data": []
                            }
                        """.trimIndent(),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.getRemoteConfigs(appUserId = null, appVersion = null, country = null, eTag = null)

        assertNull("Remote config request should NOT include X-AppActor-Nonce", capturedNonce)
        assertEquals("path-query", capturedSignatureTarget)
    }

    @Test
    fun `identify request includes nonce header`() = runBlocking {
        var capturedNonce: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedNonce = chain.request().header("X-AppActor-Nonce")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertNotNull("Identify request MUST include X-AppActor-Nonce", capturedNonce)
    }

    @Test
    fun `nonce requests ask for a request and api key bound signature`() = runBlocking {
        var binding: String? = null
        var apiKeyBinding: String? = null
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    binding = chain.request().header("X-AppActor-Signature-Binding")
                    apiKeyBinding = chain.request().header("X-AppActor-Signature-Api-Key")
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/identify_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.identify(AppActorIdentifyRequestDTO(appUserId = "user_android_123"))

        assertEquals("request", binding)
        assertEquals("include", apiKeyBinding)
    }

    @Test
    fun `a 409 for a replayed nonce is sent again once with a fresh nonce`() = runBlocking {
        val nonces = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    nonces += chain.request().header("X-AppActor-Nonce")
                    if (nonces.size == 1) {
                        response(
                            chain = chain,
                            code = 409,
                            body = """{"error":{"code":"CONFLICT","message":"Response signing nonce has already been used."}}""",
                        )
                    } else {
                        response(chain = chain, code = 204, body = "")
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.deleteUserAttribute(appUserId = "user_android_123", key = "tier")

        assertEquals(2, nonces.size)
        assertTrue(nonces[0] != nonces[1])
    }

    @Test
    fun `attributes client patches attributes route with typed json body`() = runBlocking {
        var capturedMethod = ""
        var capturedPath = ""
        var capturedBody = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedMethod = chain.request().method
                    capturedPath = chain.request().url.encodedPath
                    capturedBody = chain.request().bodyToString()
                    response(chain = chain, code = 204, body = "")
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.patchUserAttributes(
            appUserId = "user_android_123",
            request = AppActorAttributesPatchRequestDTO(
                attributes = mapOf("favorite_color" to JsonPrimitive("blue")),
                unsetAttributes = listOf("old_key"),
            ),
        )

        assertEquals("PATCH", capturedMethod)
        assertEquals("/v1/payment/users/user_android_123/attributes", capturedPath)
        assertTrue(capturedBody.contains("\"favorite_color\":\"blue\""))
        assertTrue(capturedBody.contains("\"unset_attributes\":[\"old_key\"]"))
    }

    @Test
    fun `attributes client deletes encoded attribute key`() = runBlocking {
        var capturedMethod = ""
        var capturedPath = ""
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    capturedMethod = chain.request().method
                    capturedPath = chain.request().url.encodedPath
                    response(chain = chain, code = 204, body = "")
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.deleteUserAttribute(appUserId = "user_android_123", key = "\$email")

        assertEquals("DELETE", capturedMethod)
        assertEquals("/v1/payment/users/user_android_123/attributes/\$email", capturedPath)
    }

    @Test
    fun `integration and attribution clients post planned user routes`() = runBlocking {
        val captured = mutableListOf<Triple<String, String, String>>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    captured += Triple(
                        chain.request().method,
                        chain.request().url.encodedPath,
                        chain.request().bodyToString(),
                    )
                    response(chain = chain, code = 204, body = "")
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        client.postIntegrationIdentifier(
            appUserId = "user_android_123",
            request = AppActorIntegrationIdentifierRequestDTO(type = "firebase_app_instance_id", value = "fid_123"),
        )
        client.deleteIntegrationIdentifier(
            appUserId = "user_android_123",
            type = "firebase_app_instance_id",
        )
        client.postAttribution(
            appUserId = "user_android_123",
            request = AppActorAttributionRequestDTO(
                provider = "adjust",
                status = "non_organic",
                campaignName = "spring",
                adGroupId = "ag_123",
            ),
        )

        assertEquals("POST", captured[0].first)
        assertEquals("/v1/payment/users/user_android_123/integration-identifiers", captured[0].second)
        assertTrue(captured[0].third.contains("\"type\":\"firebase_app_instance_id\""))
        assertEquals("DELETE", captured[1].first)
        assertEquals("/v1/payment/users/user_android_123/integration-identifiers/firebase_app_instance_id", captured[1].second)
        assertEquals("", captured[1].third)
        assertEquals("POST", captured[2].first)
        assertEquals("/v1/payment/users/user_android_123/attribution", captured[2].second)
        assertTrue(captured[2].third.contains("\"provider\":\"adjust\""))
        assertTrue(captured[2].third.contains("\"status\":\"non_organic\""))
        assertTrue(captured[2].third.contains("\"campaign_name\":\"spring\""))
        assertTrue(captured[2].third.contains("\"ad_group_id\":\"ag_123\""))
    }

    @Test
    fun `an unsigned offerings response is refused when signatures are required`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(
                        chain = chain,
                        code = 200,
                        body = fixture("fixtures/backend/offerings_android_sample.json"),
                    )
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = true,
                requireResponseSignatures = true,
            ),
        )

        try {
            client.getOfferings(eTag = null)
            throw AssertionError("Expected signature exception")
        } catch (error: AppActorBackendException.Signature) {
            assertEquals("SignatureMissing", error.result.name)
        }
    }

    @Test
    fun `a padded api key is sent trimmed, and signatures are checked with the trimmed key`() = runBlocking {
        // A BOM, and a newline as a key read from a file ends with: OkHttp refuses a header holding either.
        val paddedApiKey = "\uFEFF pk_test_123\n\u00A0"
        val sentAuthorization = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    sentAuthorization += chain.request().header("Authorization")
                    response(chain = chain, code = 200, body = fixture("fixtures/backend/offerings_android_sample.json"))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
            apiKey = paddedApiKey,
        )

        client.getOfferings(eTag = null)

        assertEquals(listOf("Bearer pk_test_123"), sentAuthorization)
        // The key salt-signed responses are verified with.
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("pk_test_123", AppActorConfiguration(context = context, apiKey = paddedApiKey).apiKey)
    }

    @Test
    fun `a 304 for another etag is fetched again without the validator`() = runBlocking {
        val sentValidators = mutableListOf<String?>()
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    sentValidators += chain.request().header("If-None-Match")
                    if (sentValidators.size == 1) {
                        // A proxy sent If-None-Match: * instead, and the server answered its current ETag.
                        response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E1\""))
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/customer_android_active.json"),
                            headers = mapOf("ETag" to "\"E1\""),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getCustomer(appUserId = "user_android_123", eTag = "\"E0\"")

        assertEquals(listOf("\"E0\"", null), sentValidators)
        assertFalse(result.isNotModified)
        assertNotNull(result.body)
    }

    @Test
    fun `a 304 to a request without a validator is refused`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E1\""))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        try {
            client.getCustomer(appUserId = "user_android_123", eTag = null)
            throw AssertionError("Expected HTTP exception")
        } catch (error: AppActorBackendException.Http) {
            assertEquals(304, error.statusCode)
            assertEquals("CACHE_INCONSISTENCY", error.error?.code)
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `a 304 for the sent weak etag revalidates the cache`() = runBlocking {
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    response(chain = chain, code = 304, body = "", headers = mapOf("ETag" to "\"E0\""))
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.getCustomer(appUserId = "user_android_123", eTag = "W/\"E0\"")

        assertTrue(result.isNotModified)
    }

    @Test
    fun `login is sent again after a concurrent merge conflict`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = backendClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (attempts.incrementAndGet() == 1) {
                        response(
                            chain = chain,
                            code = 409,
                            body = """
                                {
                                  "requestId": "req_login_409",
                                  "error": {
                                    "code": "CONFLICT",
                                    "message": "Concurrent identity merge in progress, please retry"
                                  }
                                }
                            """.trimIndent(),
                        )
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = fixture("fixtures/backend/identify_android_sample.json"),
                        )
                    }
                }
                .build(),
            options = AppActorConfiguration.Options(
                verifyResponseSignatures = false,
                requireResponseSignatures = false,
            ),
        )

        val result = client.login(
            AppActorLoginRequestDTO(currentAppUserId = "appactor-anon-1", newAppUserId = "user_android_123"),
        )

        assertEquals(2, attempts.get())
        assertEquals("user_android_123", result.body?.appUserId)
    }

    @Test
    fun `503 Retry-After header populates retryAfterSeconds on Http exception and AppActorError Server`() = runBlocking {
        val attempts = AtomicInteger(0)
        val client = localInterceptedClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    response(
                        chain = chain,
                        code = 503,
                        body = """
                            {
                              "requestId": "req_503_retry_after",
                              "error": {
                                "code": "TEMPORARY_UNAVAILABLE",
                                "message": "Experiment settings changed"
                              }
                            }
                        """.trimIndent(),
                        headers = mapOf("Retry-After" to "7"),
                    )
                }
                .build(),
        )

        val thrown = try {
            client.postGoogleReceipt(
                AppActorGoogleReceiptRequestDTO(
                    appUserId = "user_android_123",
                    packageName = "com.appactor.android",
                    environment = "production",
                    productId = "com.appactor.pro.monthly",
                    productType = "subscription",
                    purchaseToken = "tok_503",
                    purchaseTime = "1710000000000",
                    purchaseState = "PURCHASED",
                    sourceIntent = "purchase",
                    idempotencyKey = "google:purchase:tok_503",
                ),
            )
            throw AssertionError("Expected 503 Http exception")
        } catch (error: AppActorBackendException.Http) {
            error
        }

        assertEquals(1, attempts.get())
        assertEquals(503, thrown.statusCode)
        assertEquals(7.0, thrown.retryAfterSeconds)

        val mapped = thrown.toAppActorError("fallback") as AppActorError.Server
        assertEquals(503, mapped.statusCode)
        assertEquals(7.0, mapped.retryAfterSeconds)
    }

    @Test
    fun `503 retry respects Retry-After delay and preserves X-AppActor-Experiment-Sticky across resigned retries`() = runBlocking {
        val seenStickyHeaders = mutableListOf<String?>()
        val attemptTimestampsMs = mutableListOf<Long>()
        val client = localInterceptedClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    seenStickyHeaders += chain.request().header(AppActorExperimentStickyHeader.HEADER_NAME)
                    attemptTimestampsMs += System.currentTimeMillis()
                    if (seenStickyHeaders.size == 1) {
                        response(
                            chain = chain,
                            code = 503,
                            body = """{"requestId":"req_503_1","error":{"code":"TEMPORARY_UNAVAILABLE","message":"retry"}}""",
                            headers = mapOf("Retry-After" to "1"),
                        )
                    } else {
                        response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_eval_ok","data":{"assignments":{}}}""",
                            headers = mapOf("x-appactor-experiment-sticky" to "v1.rotated.sig2"),
                        )
                    }
                }
                .build(),
        )

        val result = client.postExperimentsEvaluate(
            appUserId = "user_android_123",
            appVersion = "1.0.0",
            country = "US",
            stickyToken = "v1.initial.sig1",
        )

        assertEquals(2, seenStickyHeaders.size)
        assertEquals("v1.initial.sig1", seenStickyHeaders[0])
        assertEquals("v1.initial.sig1", seenStickyHeaders[1])
        assertTrue(
            "Expected retry delay >= 900ms from Retry-After: 1, got ${attemptTimestampsMs[1] - attemptTimestampsMs[0]}ms",
            attemptTimestampsMs[1] - attemptTimestampsMs[0] >= 900L,
        )
        assertEquals("v1.rotated.sig2", result.experimentStickyToken)
    }

    @Test
    fun `sticky header propagates on evaluate assignment exposure login, falls back to JSON stickyToken, rejects invalid tokens, and stays off offerings and remote-config`() = runBlocking {
        val recordedHeaders = mutableListOf<Pair<String, String?>>()
        val client = localInterceptedClient(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    recordedHeaders += path to chain.request().header(AppActorExperimentStickyHeader.HEADER_NAME)
                    when {
                        path == "/v1/experiments/evaluate" -> response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_eval","data":{"assignments":{},"stickyToken":"v1.from_json.sig"}}""",
                        )
                        path.endsWith("/assignments") -> response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_assign","data":{"inExperiment":false,"stickyToken":"v1.assign_json.sig"}}""",
                        )
                        path == "/v1/experiments/exposures" -> response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_exp","data":{"accepted":true}}""",
                            headers = mapOf("X-APPACTOR-EXPERIMENT-STICKY" to "v1.from_header.sig"),
                        )
                        path == "/v1/payment/login" -> response(
                            chain = chain,
                            code = 200,
                            body = """
                                {
                                  "requestDate": "2026-12-11T00:00:00.000Z",
                                  "requestDateMs": 1796947200000,
                                  "requestId": "req_login",
                                  "appUserId": "user_target",
                                  "customer": {
                                    "appUserId": "user_target",
                                    "firstSeen": "2026-12-11T00:00:00.000Z",
                                    "lastSeen": "2026-12-11T00:00:00.000Z",
                                    "entitlements": {},
                                    "subscriptions": {},
                                    "nonSubscriptions": {}
                                  }
                                }
                            """.trimIndent(),
                            headers = mapOf("x-appactor-experiment-sticky" to "v1.resigned.sig"),
                        )
                        path == "/v1/payment/offerings" -> response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_off","data":{"offerings":[],"productEntitlements":{}}}""",
                        )
                        path == "/v1/remote-config" -> response(
                            chain = chain,
                            code = 200,
                            body = """{"requestId":"req_rc","data":[]}""",
                        )
                        else -> response(chain = chain, code = 404, body = "{}")
                    }
                }
                .build(),
        )

        val evalRes = client.postExperimentsEvaluate("u1", "1.0.0", "US", stickyToken = "v1.send1.sig")
        assertEquals("v1.from_json.sig", evalRes.experimentStickyToken)

        val assignRes = client.postExperimentAssignment("paywall", "u1", "1.0.0", "US", stickyToken = "v1.send2.sig")
        assertEquals("v1.assign_json.sig", assignRes.experimentStickyToken)

        val expRes = client.postExperimentExposure(
            appUserId = "u1",
            request = AppActorExperimentExposureRequestDTO(experimentId = "exp_1", variantId = "var_1"),
            stickyToken = "v1.send3.sig",
        )
        assertEquals("v1.from_header.sig", expRes.experimentStickyToken)

        val loginRes = client.login(
            request = AppActorLoginRequestDTO(currentAppUserId = "appactor-anon-1", newAppUserId = "user_target"),
            stickyToken = "v1.anon.sig",
        )
        assertEquals("v1.resigned.sig", loginRes.experimentStickyToken)

        // Oversized (>4096) and non-ASCII sticky tokens must be dropped fail-open on send.
        client.postExperimentsEvaluate("u1", "1.0.0", "US", stickyToken = "a".repeat(4097))
        client.postExperimentsEvaluate("u1", "1.0.0", "US", stickyToken = "v1.bad.é")

        // CDN rule: offerings & remote-config must NEVER carry X-AppActor-Experiment-Sticky.
        client.getOfferings()
        client.getRemoteConfigs(appUserId = "u1", appVersion = "1.0.0", country = "US")

        assertEquals("/v1/experiments/evaluate" to "v1.send1.sig", recordedHeaders[0])
        assertEquals("/v1/experiments/paywall/assignments" to "v1.send2.sig", recordedHeaders[1])
        assertEquals("/v1/experiments/exposures" to "v1.send3.sig", recordedHeaders[2])
        assertEquals("/v1/payment/login" to "v1.anon.sig", recordedHeaders[3])
        assertEquals("/v1/experiments/evaluate" to null, recordedHeaders[4])
        assertEquals("/v1/experiments/evaluate" to null, recordedHeaders[5])
        assertEquals("/v1/payment/offerings" to null, recordedHeaders[6])
        assertEquals("/v1/remote-config" to null, recordedHeaders[7])

        // Oversized & non-ASCII response tokens must also be sanitized to null.
        assertNull(AppActorExperimentStickyHeader.sanitize("x".repeat(4097)))
        assertNull(AppActorExperimentStickyHeader.sanitize("v1.abc.é"))
        assertNull(AppActorExperimentStickyHeader.sanitize("v1.abc\r\nInjected: 1"))
    }

    private fun localInterceptedClient(
        okHttpClient: OkHttpClient,
        apiKey: String = "pk_test_123",
    ): AppActorHttpBackendClient {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AppActorHttpBackendClient(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = apiKey,
                baseUrl = "http://127.0.0.1:18080",
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = false,
                    requireResponseSignatures = false,
                ),
            ),
            okHttpClient = okHttpClient,
        )
    }

    private fun backendClient(
        okHttpClient: OkHttpClient,
        options: AppActorConfiguration.Options,
        apiKey: String = "pk_test_123",
    ): AppActorHttpBackendClient {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AppActorHttpBackendClient(
            configuration = AppActorConfiguration(
                context = context,
                apiKey = apiKey,
                baseUrl = "https://api.appactor.com",
                options = options,
            ),
            okHttpClient = okHttpClient,
        )
    }

    private fun response(
        chain: Interceptor.Chain,
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val responseBuilder = Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERROR")
            .body(body.toResponseBody("application/json".toMediaType()))

        headers.forEach { (key, value) ->
            responseBuilder.header(key, value)
        }

        return responseBuilder.build()
    }

    private fun okhttp3.Request.bodyToString(): String {
        val buffer = okio.Buffer()
        body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun fixture(path: String): String {
        return requireNotNull(javaClass.classLoader?.getResource(path)) {
            "Missing fixture: $path"
        }.readText()
    }
}
