package com.appactor.android.api

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.billing.AppActorStoreProduct
import com.appactor.android.managers.PlayDeviceIdentifiers
import com.appactor.android.managers.AdvertisingInfo
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorError
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorReceiptPipelineEvent
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorStoreCapability
import com.appactor.android.models.AppActorStorefront
import com.appactor.android.models.appActorPublicReceiptId
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class AppActorStartupTests {

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `customer publication during device lookup preserves identifiers in the same session`() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CountDownLatch(1)
        val sent = ConcurrentHashMap<String, String>()
        val gaid = "12345678-1234-1234-1234-123456789abc"
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        mockkConstructor(PlayDeviceIdentifiers::class)
        try {
            every { anyConstructed<PlayDeviceIdentifiers>().appSetId() } answers {
                lookupStarted.complete(Unit)
                check(releaseLookup.await(5, TimeUnit.SECONDS))
                "app-set"
            }
            every { anyConstructed<PlayDeviceIdentifiers>().advertisingId() } returns AdvertisingInfo(gaid, false)
            TestBackendServer { request ->
                when (request.path?.substringBefore("?")) {
                    "/v1/customers/user_ids" -> jsonResponse(customerEnvelope("req_customer", "user_ids"))
                    "/v1/payment/users/user_ids/attributes" -> jsonResponse("""{"requestId":"req_attr"}""")
                    "/v1/payment/users/user_ids/integration-identifiers" -> {
                        val body = JSONObject(request.body.readUtf8())
                        sent[body.getString("type")] = body.getString("value")
                        MockResponse().setResponseCode(204)
                    }
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                backend.configure("user_ids")
                AppActor.awaitBootstrapForTests()
                val collecting = async { AppActor.collectDeviceIdentifiers() }
                try {
                    withTimeout(5_000) { lookupStarted.await() }
                    AppActor.getCustomerInfo(forceRefresh = true)
                } finally {
                    releaseLookup.countDown()
                }
                collecting.await()
                assertFalse(sent["appactor_install_id"].isNullOrBlank())
                assertEquals("app-set", sent["app_set_id"])
                assertEquals(gaid, sent["gps_adid"])
            }
        } finally {
            unmockkConstructor(PlayDeviceIdentifiers::class)
            resetApiTestState()
        }
    }

    @Test
    fun `configure returns with startup customer offerings store readiness and local app user id available`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val requestedCustomerUserId = AtomicReference<String?>()
        val fakeStoreAdapter = FakeStoreAdapter(
            storefront = AppActorStorefront(
                store = AppActorStore.PlayStore,
                countryCode = "US",
            ),
            capabilities = linkedSetOf(
                AppActorStoreCapability.Purchases,
                AppActorStoreCapability.Subscriptions,
                AppActorStoreCapability.Storefront,
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    requestedCustomerUserId.set(appUserId)
                    customerEnvelope(
                        requestId = "req_customer_startup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = null,
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertTrue(AppActor.isAnonymous)
            assertTrue(AppActor.appUserId?.startsWith("appactor-anon-") == true)
            assertEquals(fakeStoreAdapter.storefront, AppActor.getStorefront())
            assertEquals(fakeStoreAdapter.capabilities, AppActor.getStoreCapabilities())
            assertTrue(AppActor.canMakePurchases(setOf(AppActorStoreCapability.Purchases)))

            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
            assertEquals(AppActor.appUserId, requestedCustomerUserId.get())
        }
    }

    @Test
    fun `configure does not wait for startup offerings enrichment to finish`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val queryStarted = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            queryProductDetailsStarted = queryStarted,
            releaseQueryProductDetails = releaseQuery,
            resolvedProducts = startupFixtureProducts(),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(startupOfferingsFixture())

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_startup_non_blocking",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            val configureFinished = CountDownLatch(1)
            val configureError = AtomicReference<Throwable?>()
            Thread {
                try {
                    runBlocking {
                        AppActor.configure(
                            AppActorConfiguration(
                                context = context,
                                apiKey = "pk_test_123",
                                appUserId = "user_android_123",
                                baseUrl = backend.baseUrl,
                                options = testOptionsForLocalBackend(),
                            )
                        )
                    }
                } catch (throwable: Throwable) {
                    configureError.set(throwable)
                } finally {
                    configureFinished.countDown()
                }
            }.start()

            assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
            assertTrue(configureFinished.await(5, TimeUnit.SECONDS))
            configureError.get()?.let { throw AssertionError("configure failed", it) }

            assertEquals("user_android_123", AppActor.appUserId)
            assertNull(AppActor.customerInfo.appUserId)
            assertNull(AppActor.cachedOfferings)

            releaseQuery.countDown()
            withTimeout(5_000L) {
                while (AppActor.cachedOfferings == null) {
                    kotlinx.coroutines.delay(10)
                }
            }
            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
        }
    }

    @Test
    fun `configure does not wait for startup offerings api warmup to finish`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val offeringsRequested = CountDownLatch(1)
        val releaseOfferings = CountDownLatch(1)
        val customerRequested = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            resolvedProducts = startupFixtureProducts(),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> {
                    offeringsRequested.countDown()
                    releaseOfferings.await(5, TimeUnit.SECONDS)
                    jsonResponse(startupOfferingsFixture())
                }

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerRequested.countDown()
                    customerEnvelope(
                        requestId = "req_customer_startup_offer_warmup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            val configureFinished = CountDownLatch(1)
            val configureError = AtomicReference<Throwable?>()
            Thread {
                try {
                    runBlocking {
                        AppActor.configure(
                            AppActorConfiguration(
                                context = context,
                                apiKey = "pk_test_123",
                                appUserId = "user_android_123",
                                baseUrl = backend.baseUrl,
                                options = testOptionsForLocalBackend(),
                            )
                        )
                    }
                } catch (throwable: Throwable) {
                    configureError.set(throwable)
                } finally {
                    configureFinished.countDown()
                }
            }.start()

            assertTrue(offeringsRequested.await(5, TimeUnit.SECONDS))
            assertTrue(customerRequested.await(5, TimeUnit.SECONDS))
            assertTrue(configureFinished.await(5, TimeUnit.SECONDS))
            configureError.get()?.let { throw AssertionError("configure failed", it) }

            assertEquals("user_android_123", AppActor.appUserId)
            assertNull(AppActor.customerInfo.appUserId)
            assertNull(AppActor.cachedOfferings)

            releaseOfferings.countDown()
            withTimeout(5_000L) {
                while (AppActor.cachedOfferings == null) {
                    kotlinx.coroutines.delay(10)
                }
            }
            AppActor.awaitBootstrapForTests()
            assertEquals(AppActor.appUserId, AppActor.customerInfo.appUserId)
        }
    }

    @Test
    fun `receipt pipeline callback can be installed before configure`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val callback: (com.appactor.android.models.AppActorReceiptPipelineEvent) -> Unit = { }
        val fakeStoreAdapter = FakeStoreAdapter()
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        AppActor.onReceiptPipelineEvent = callback

        assertTrue(AppActor.onReceiptPipelineEvent === callback)

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_callback_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_callback_startup",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = null,
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
        }

        assertTrue(AppActor.onReceiptPipelineEvent === callback)
    }

    @Test
    fun `customer info callback survives reset and fires again after reconfigure`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deliveredUserIds = ConcurrentHashMap.newKeySet<String>()
        val callbackLatch = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter()
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        AppActor.onCustomerInfoChanged = { info ->
            val appUserId = info.appUserId
            if (appUserId == "user_reset_b" && deliveredUserIds.add(appUserId)) {
                callbackLatch.countDown()
            }
        }

        TestBackendServer { request ->
            when (val path = request.path?.substringBefore("?")) {
                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_callback_reconfigure",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                else -> if (path?.startsWith("/v1/customers/") == true) {
                    val appUserId = path.substringAfter("/v1/customers/")
                    customerEnvelope(
                        requestId = "req_customer_callback_reconfigure_$appUserId",
                        appUserId = appUserId,
                    ).let(::jsonResponse)
                } else {
                    jsonResponse("{}", 404)
                }
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_reset_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            AppActor.reset()

            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_reset_b",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )
            assertTrue(awaitMainThreadCallback(callbackLatch))
        }

        assertTrue(deliveredUserIds.contains("user_reset_b"))
    }

    @Test
    fun `fallback offerings set before configure are still served after reset`() = runBlocking {
        AppActor.setFallbackOfferings(startupOfferingsFixture().toByteArray())

        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_a")
            AppActor.reset()
            backend.configure("user_fallback_b")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `fallback offerings set after configure are still served after reset`() = runBlocking {
        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_a")
            startupOfferingsFixture().byteInputStream().use { AppActor.setFallbackOfferings(it) }
            AppActor.reset()
            backend.configure("user_fallback_b")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `a fallback file holding only the data object is served`() = runBlocking {
        // The endpoint body's data object, the shape iOS took first: one file serves both platforms.
        val dataObject = AppActorBackendJson.instance.parseToJsonElement(startupOfferingsFixture())
            .jsonObject.getValue("data")
        val file = java.io.File.createTempFile("offerings", ".json")
        try {
            file.writeText(dataObject.toString())
            AppActor.setFallbackOfferings(file)
        } finally {
            file.delete()
        }

        offlineOfferingsBackend().use { backend ->
            backend.configure("user_fallback_data")

            assertEquals("off_main_android", AppActor.offerings().current?.id)
        }
    }

    @Test
    fun `fallback read and decode failures use the same error`() {
        val missing = java.io.File.createTempFile("missing", ".json")
        assertTrue(missing.delete())
        val readFailure = runCatching { AppActor.setFallbackOfferings(missing) }.exceptionOrNull()
        assertTrue(readFailure is AppActorError.Decoding)
        val decodeFailure = runCatching { AppActor.setFallbackOfferings("{}".byteInputStream()) }.exceptionOrNull()
        assertTrue(decodeFailure is AppActorError.Decoding)
    }

    @Test
    fun `a fallback file without offerings is a decoding error`() {
        listOf("{}", """{"data":{}}""", """{"requestId":"req_1","currentOffering":null}""").forEach { json ->
            val error = runCatching { AppActor.setFallbackOfferings(json.toByteArray()) }.exceptionOrNull()

            assertTrue(json, error is AppActorError.Decoding)
        }
    }

    @Test
    fun `queued receipt callback from a previous runtime is dropped after reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val callbackLatch = CountDownLatch(1)

        AppActor.onReceiptPipelineEvent = {
            callbackLatch.countDown()
        }

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_runtime_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            val publishMethod = AppActor::class.java.getDeclaredMethod(
                "publishReceiptPipelineEvent",
                java.lang.Long.TYPE,
                AppActorReceiptPipelineEvent::class.java,
            ).apply {
                isAccessible = true
            }

            shadowOf(Looper.getMainLooper()).pause()
            Thread {
                publishMethod.invoke(
                    AppActor,
                    currentRuntimeSessionId(),
                    AppActorReceiptPipelineEvent.RetryScheduled(
                        key = appActorPublicReceiptId("raw_receipt_key_runtime_a"),
                        productId = "com.appactor.pro.monthly",
                        retryCount = 1,
                        nextRetryAtMillis = 1_234L,
                        errorCode = "NETWORK_TIMEOUT",
                        appUserId = "user_runtime_a",
                    ),
                )
            }.apply {
                start()
                join()
            }

            AppActor.reset()
            assertFalse(awaitMainThreadCallback(callbackLatch, timeoutMillis = 500L))
        }
    }

    @Test
    fun `configure returns immediately while startup purchase sync finishes asynchronously`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val purchaseSyncCalls = AtomicInteger(0)
        val syncStarted = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        val fakeStoreAdapter = FakeStoreAdapter(
            activePurchases = listOf(
                com.appactor.android.billing.AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = com.appactor.android.models.AppActorProductType.Subscription,
                    purchaseToken = "token_startup_sync_blocked",
                    orderId = "GPA.startup.blocked.1234",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_startup_sync_blocked\"}",
                    purchaseSignature = "signature_startup_sync_blocked",
                )
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (request.path?.substringBefore("?")) {
                "/v1/payment/sync/google" -> {
                    purchaseSyncCalls.incrementAndGet()
                    syncStarted.countDown()
                    releaseSync.await(5, TimeUnit.SECONDS)
                    jsonResponse(
                        """
                            {
                              "requestId": "req_sync_default_startup",
                              "appUserId": "user_android_123",
                              "customer": {
                                "entitlements": {},
                                "subscriptions": {},
                                "nonSubscriptions": {}
                              },
                              "syncedCount": 1,
                              "transferred": false,
                              "results": [
                                {
                                  "purchaseToken": "token_startup_sync_blocked",
                                  "productId": "com.appactor.pro.monthly",
                                  "basePlanId": "monthly001",
                                  "offerId": "intro7d",
                                  "status": "synced"
                                }
                              ]
                            }
                        """.trimIndent(),
                    )
                }

                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_default_startup",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                "/v1/customers/user_android_123" -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_default_startup",
                        appUserId = "user_android_123",
                    ),
                )

                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            // configure() returns non-blocking without waiting for startup network sync.
            assertEquals("user_android_123", AppActor.appUserId)
            assertTrue(syncStarted.await(5, TimeUnit.SECONDS))
            releaseSync.countDown()
            assertEquals(1, purchaseSyncCalls.get())
        }
    }

    @Test
    fun `startup purchase sync uses local app user id before posting receipts`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val receiptPosted = CountDownLatch(1)
        val postedAppUserId = AtomicReference<String?>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123").save(
            "local_user_123",
            com.appactor.android.storage.AppActorQueuedAttributeMutation(integrationIdentifiers = mapOf("gclid" to "pending")),
        )
        val fakeStoreAdapter = FakeStoreAdapter(
            activePurchases = listOf(
                com.appactor.android.billing.AppActorStorePurchase(
                    productId = "com.appactor.pro.monthly",
                    productType = com.appactor.android.models.AppActorProductType.Subscription,
                    purchaseToken = "token_startup_sync_123",
                    orderId = "GPA.startup.1234",
                    purchaseTimeMillis = 1_710_000_000_000,
                    purchaseState = com.appactor.android.billing.AppActorStorePurchaseState.Purchased,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                    isAcknowledged = false,
                    isAutoRenewing = true,
                    rawPurchaseData = "{\"purchaseToken\":\"token_startup_sync_123\"}",
                    purchaseSignature = "signature_startup_sync_123",
                )
            ),
        )
        AppActor.storeAdapterFactory = { fakeStoreAdapter }

        TestBackendServer { request ->
            when (request.path?.substringBefore("?")) {
                "/v1/payment/users/local_user_123/attributes" -> {
                    calls += "profile"
                    MockResponse().setResponseCode(204)
                }
                "/v1/payment/users/local_user_123/integration-identifiers" -> {
                    calls += "id"
                    MockResponse().setResponseCode(204)
                }
                "/v1/payment/receipts/google" -> {
                    calls += "receipt"
                    val payload = AppActorBackendJson.instance.decodeFromString<AppActorGoogleReceiptRequestDTO>(
                        request.body.readUtf8()
                    )
                    postedAppUserId.set(payload.appUserId)
                    receiptPosted.countDown()
                    jsonResponse(
                        googleReceiptEnvelope(
                            requestId = "req_receipt_sync_order",
                            appUserId = "local_user_123",
                        ),
                    )
                }

                "/v1/payment/offerings" -> jsonResponse(
                    """
                        {
                          "requestId": "req_offerings_sync_order",
                          "data": {
                            "offerings": [],
                            "productEntitlements": {}
                          }
                        }
                    """.trimIndent(),
                )

                "/v1/customers/local_user_123" -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_sync_order",
                        appUserId = "local_user_123",
                    ),
                )

                else -> jsonResponse("{}", 404)
            }
        }.use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "local_user_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = false,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertTrue(receiptPosted.await(5, TimeUnit.SECONDS))
            assertEquals("local_user_123", postedAppUserId.get())
            assertEquals(listOf("profile", "id", "receipt"), calls.toList())
        }
    }

    /**
     * A backend whose offerings always fail over to the cache: a 304 to a request without an ETag
     * is refused at once, where a 5xx would be retried for seconds.
     */
    private fun offlineOfferingsBackend(): TestBackendServer {
        val fakeStoreAdapter = FakeStoreAdapter(resolvedProducts = startupFixtureProducts())
        AppActor.storeAdapterFactory = { fakeStoreAdapter }
        return TestBackendServer { request ->
            val path = request.path?.substringBefore("?").orEmpty()
            when {
                path == "/v1/payment/offerings" -> MockResponse().setResponseCode(304)
                path.startsWith("/v1/customers/") -> jsonResponse(
                    customerEnvelope(
                        requestId = "req_customer_fallback",
                        appUserId = path.substringAfter("/v1/customers/"),
                    ),
                )
                else -> jsonResponse("{}", 404)
            }
        }
    }

    @Test
    fun consentAndOptInPreferencesSendOnlyValidSignals() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
        val key = "IABTCF_TCString"
        val received = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        prefs.edit().putString(key, "CO.test").commit()
        try {
            TestBackendServer { request ->
                when (request.path?.substringBefore("?")) {
                    "/v1/customers/consent" -> jsonResponse(customerEnvelope("customer", "consent"))
                    "/v1/payment/users/consent/attributes" -> {
                        received.add(JSONObject(request.body.readUtf8()).getJSONObject("attributes"))
                        MockResponse().setResponseCode(204)
                    }
                    else -> jsonResponse("{}", 404)
                }
            }.use { backend ->
                backend.configure("consent")
                AppActor.awaitBootstrapForTests()
                val profile = received.first()
                assertFalse(profile.has("\$tcString"))
                assertEquals(android.os.Build.VERSION.SDK_INT.toString(), profile.get("\$osApiLevel"))
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                assertEquals(androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info).toString(), profile.get("\$appBuild"))
                received.clear()
                AppActor.setAdConsent(adUserData = false, adPersonalization = true, tcString = "CO.manual")
                assertEquals(false, received.single().get("\$adUserData"))
                assertEquals(true, received.single().get("\$adPersonalization"))
                assertEquals("CO.manual", received.single().get("\$tcString"))
                AppActor.collectIabTcfConsent()
                assertEquals("CO.test", received.last().get("\$tcString"))
                for (invalid in listOf("", " ", "bad tc", "a".repeat(1025))) {
                    prefs.edit().putString(key, invalid).commit()
                    AppActor.collectIabTcfConsent()
                }
                prefs.edit().putInt(key, 1).commit()
                AppActor.collectIabTcfConsent()
                for (invalid in listOf("a".repeat(1025), "a\u200bb", "a\u0085b", "a\uFEFFb", "a\u001cb")) {
                    assertTrue(runCatching { AppActor.setAdConsent(tcString = invalid) }.isFailure)
                }
                assertEquals(2, received.size)
            }
        } finally {
            prefs.edit().remove(key).commit()
        }
    }

    private suspend fun TestBackendServer.configure(appUserId: String) {
        AppActor.configure(
            AppActorConfiguration(
                context = ApplicationProvider.getApplicationContext<Context>(),
                apiKey = "pk_test_123",
                appUserId = appUserId,
                baseUrl = baseUrl,
                options = testOptionsForLocalBackend(),
            )
        )
    }

    /** The Play products of offerings_android_sample.json, so its packages survive enrichment. */
    private fun startupFixtureProducts(): List<AppActorStoreProduct> = listOf(
        AppActorStoreProduct(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "intro7d",
            localizedPrice = "$4.99",
        ),
        AppActorStoreProduct(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Consumable,
            localizedPrice = "$1.99",
        ),
    )

    private fun startupOfferingsFixture(): String {
        return requireNotNull(
            javaClass.classLoader?.getResource("fixtures/backend/offerings_android_sample.json")
        ).readText()
    }
}
