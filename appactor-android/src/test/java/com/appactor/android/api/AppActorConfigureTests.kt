package com.appactor.android.api

import com.appactor.android.storage.appActorPreferences
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.cache.AppActorCacheDiskStore
import com.appactor.android.cache.AppActorCacheEntry
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorOptions
import com.appactor.android.models.AppActorOffering
import com.appactor.android.models.AppActorOfferings
import com.appactor.android.models.AppActorPackage
import com.appactor.android.models.AppActorPackageType
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AppActorAtomicJsonPostedLedgerStore
import com.appactor.android.storage.AppActorAtomicJsonReceiptQueueStore
import com.appactor.android.models.toLegacyOptions
import com.appactor.android.billing.AppActorStoreAdapter
import com.appactor.android.pipeline.AppActorRetryConfiguration
import com.appactor.android.storage.AppActorReceiptQueuePhase
import com.appactor.android.storage.AppActorSharedPrefsIdentityStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class AppActorConfigureTests {
    @Test
    fun resetWipesIdentityAndReceiptsEvenIfAttributeStorageIsBlocked() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", "alice", backend.baseUrl, options = testOptionsForLocalBackend())
            AppActor.configure(config)
            AppActor.awaitBootstrapForTests()
            val prefs = File(config.storageDirectory, "preferences")
            val queue = "appactor_attribute_queue_" + AppActorCacheResource.apiKeyScopeHash(config.apiKey)
            context.appActorPreferences(queue).edit().putString("pending", "offline").apply()
            AppActorAtomicJsonPostedLedgerStore(context).markPosted("paid")
            val file = File(prefs, "$queue.json")
            file.delete()
            file.mkdirs()
            File(file, "block").writeText("blocked")
            File(prefs, "$queue.json.new").mkdirs()
            val failure = runCatching { AppActor.reset() }.exceptionOrNull()
            assertTrue(failure is com.appactor.android.models.AppActorError)
            assertNull(AppActorSharedPrefsIdentityStore(context).currentAppUserId)
            assertTrue(AppActorAtomicJsonPostedLedgerStore(context).snapshot().isEmpty())
        }
    }

    @Test
    fun temporaryReadFailureIsNotTreatedAsAMissingRetryConfiguration() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.noBackupFilesDir, "appactor/receipt-retry.properties")
        assertNull(AppActorRetryConfiguration.load(context))
        file.mkdirs()
        try {
            assertTrue(runCatching { AppActorRetryConfiguration.load(context) }.exceptionOrNull() is java.io.IOException)
        } finally {
            file.delete()
        }
    }

    @Test
    fun configurationOpensDeviceStorageOffMainAndResetClearsForegroundRetry() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainAccesses = CopyOnWriteArrayList<String>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File {
                if (Looper.myLooper() == Looper.getMainLooper()) mainAccesses += "noBackupFilesDir"
                return super.getNoBackupFilesDir()
            }
        }
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val retry = File(app.noBackupFilesDir, "appactor/receipt-retry.properties")
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            AppActor.configure(config)
            assertTrue(retry.exists())
            AppActor.reset()
            assertFalse(retry.exists())
            assertTrue(mainAccesses.toString(), mainAccesses.isEmpty())
        }
    }

    @Test
    fun coldRetryMustSelectProjectBeforeOpeningReceiptFile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val posts = CopyOnWriteArrayList<String>()
        TestBackendServer { request ->
            posts += request.path.orEmpty()
            jsonResponse(googleReceiptEnvelope("retry", "user_android_123"))
        }.use { backend ->
            val factory = com.appactor.android.internal.runtime.AppActorRuntimeFactory(
                storeAdapterFactory = { FakeStoreAdapter() }, appVersionProvider = { "1" }, countryProvider = { "TR" },
            )
            fun config(key: String) = AppActorConfiguration(context, key, baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            val runtime = factory.create(config("pk_A"), 1, onPipelineEvent = {})
            runtime.receiptQueueStore.upsert(queueItem())
            runtime.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            AppActorRetryConfiguration.save(config("pk_B"))
            assertFalse(AppActor.drainAfterProcessDeath(context))
            assertTrue(posts.isEmpty())
            val again = factory.create(config("pk_A"), 2, onPipelineEvent = {})
            assertEquals(1, again.receiptQueueStore.snapshot().size)
            again.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            Unit
        }
    }


    @Test
    fun `cold retry drains without installing a runtime and reset clears configuration`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppActor.storeAdapterFactory = { FakeStoreAdapter() }
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore(context, "pk_test").save(
            "user_android_123",
            com.appactor.android.storage.AppActorQueuedAttributeMutation(integrationIdentifiers = mapOf("gclid" to "pending")),
        )
        TestBackendServer { request ->
            when {
                request.path.orEmpty().endsWith("/integration-identifiers") -> {
                    calls += "identifier"
                    okhttp3.mockwebserver.MockResponse().setResponseCode(204)
                }
                else -> {
                    if (request.path.orEmpty().endsWith("/receipts/google")) calls += "receipt"
                    jsonResponse(googleReceiptEnvelope("retry", "user_android_123"))
                }
            }
        }.use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            com.appactor.android.pipeline.AppActorRetryConfiguration.save(config)
            com.appactor.android.storage.AppActorSharedPrefsIdentityStore(context).setAppUserId("user_android_123")
            AppActorAtomicJsonReceiptQueueStore(context).upsert(queueItem())
            assertNull(AppActor.captureOsRetryJobProcessor())
            assertFalse(AppActor.drainAfterProcessDeath(context))
            assertEquals(listOf("identifier", "receipt"), calls.toList())
            assertTrue(AppActorAtomicJsonReceiptQueueStore(context).snapshot().isEmpty())
            assertFalse(AppActor.isConfigured())
            assertNotNull(com.appactor.android.pipeline.AppActorRetryConfiguration.load(context))
            AppActor.configure(config)
            AppActor.reset()
            assertNull(com.appactor.android.pipeline.AppActorRetryConfiguration.load(context))
        }
    }

    private class StalledBilling : AppActorStoreAdapter by FakeStoreAdapter() {
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()

        override suspend fun acknowledgePurchase(purchaseToken: String) {
            started.complete(Unit)
            awaitCancellation()
        }

        override fun shutdown() {
            closed.complete(Unit)
        }
    }

    private fun prepareColdRetry(config: AppActorConfiguration): StalledBilling {
        val context = config.applicationContext
        AppActorRetryConfiguration.save(config)
        AppActorSharedPrefsIdentityStore(context).setAppUserId("user_android_123")
        AppActorAtomicJsonReceiptQueueStore(context).upsert(
            queueItem(phase = AppActorReceiptQueuePhase.NeedsFinish).copy(shouldAcknowledge = true)
        )
        return StalledBilling().also { adapter -> AppActor.storeAdapterFactory = { adapter } }
    }

    @Test
    fun `configure takes the queue only after stalled cold billing shuts down and does not reschedule`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl, options = testOptionsForLocalBackend())
            val adapter = prepareColdRetry(config)
            val job = async { AppActor.drainAfterProcessDeath(context) }
            withTimeout(5000) { adapter.started.await() }
            AppActor.storeAdapterFactory = {
                assertTrue(adapter.closed.isCompleted)
                FakeStoreAdapter()
            }
            withTimeout(3000) { AppActor.configure(config) }
            assertFalse(job.await())
            assertTrue(AppActor.isConfigured())
            assertFalse(AppActor.drainAfterProcessDeath(context))
            AppActor.reset()
        }
    }

    @Test
    fun `reset stops cold billing even without a configured runtime`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = prepareColdRetry(AppActorConfiguration(context, "pk_test"))
        val job = async { AppActor.drainAfterProcessDeath(context) }
        withTimeout(5000) { adapter.started.await() }
        withTimeout(3000) { AppActor.reset() }
        assertTrue(adapter.closed.isCompleted)
        assertFalse(job.await())
        assertNull(AppActorRetryConfiguration.load(context))
    }

    @Test
    fun `cold billing timeout keeps unfinished receipt and requests retry`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = prepareColdRetry(AppActorConfiguration(context, "pk_test"))
        assertTrue(withTimeout(5000) { AppActor.drainAfterProcessDeath(context, timeoutMillis = 1000) })
        assertTrue(adapter.started.isCompleted)
        assertTrue(adapter.closed.isCompleted)
        val item = AppActorAtomicJsonReceiptQueueStore(context).snapshot().single()
        assertEquals(AppActorReceiptQueuePhase.NeedsFinish, item.phase)
        assertEquals(0, item.retryCount)
    }

    @Test
    fun `unsigned 404 never becomes customer not found`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TestBackendServer { jsonResponse("{}", 404) }.use { backend ->
            val config = AppActorConfiguration(context, "pk_test", baseUrl = backend.baseUrl)
            val client = com.appactor.android.backend.client.AppActorHttpBackendClient(config)
            val failure = runCatching { client.getCustomer("user_a", null) }.exceptionOrNull()
            assertTrue(failure is com.appactor.android.backend.client.AppActorBackendException.Http && failure.statusCode == 404)
        }
    }

    @Before
    fun setUp() {
        resetApiTestState()
    }

    @Test
    fun `configure ignores repeated calls until reset`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_a",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_456",
                    appUserId = "user_b",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals("user_a", AppActor.appUserId)
        }
    }

    @Test
    fun `shared exposes singleton style api surface`() {
        assertTrue(AppActor.shared === AppActor)
    }

    @Test
    fun `is anonymous defaults true before configure`() {
        assertTrue(AppActor.isAnonymous)
        assertNull(AppActor.appUserId)
    }

    @Test
    fun `offerings lookup key helper finds offering`() {
        val mainOffering = AppActorOffering(
            id = "off_main_android",
            displayName = "Main",
            isCurrent = true,
            lookupKey = "main",
        )
        val offerings = AppActorOfferings(
            current = mainOffering,
            all = mapOf(mainOffering.id to mainOffering),
        )

        assertEquals(mainOffering, offerings.offering("off_main_android"))
        assertEquals(mainOffering, offerings.offering("main"))
    }

    @Test
    fun `offering convenience helpers expose package lookups`() {
        val monthlyPackage = AppActorPackage(
            id = "monthly",
            packageType = AppActorPackageType.Monthly,
            store = com.appactor.android.models.AppActorStore.PlayStore,
            productId = "monthly_sku",
        )
        val offering = AppActorOffering(
            id = "off_main_android",
            packages = listOf(monthlyPackage),
        )

        assertEquals("off_main_android", offering.displayName)
        assertEquals(monthlyPackage, offering.monthly)
        assertEquals(monthlyPackage, offering.packageFor(AppActorPackageType.Monthly))
        assertNull(offering.annual)
    }

    @Test
    fun `configuration stores application context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = AppActorConfiguration(
            context = context,
            apiKey = "pk_test_123",
        )

        assertEquals(context.applicationContext, configuration.applicationContext)
    }

    @Test
    fun `app actor options configure seeds anonymous identity with parity defaults`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_options",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertTrue(AppActor.shared.isAnonymous)
            assertTrue(AppActor.shared.appUserId?.startsWith("appactor-anon-") == true)
        }
    }

    @Test
    fun `configure automatically sends privacy safe profile context`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        val attributeBodies = CopyOnWriteArrayList<String>()
        val requestPaths = CopyOnWriteArrayList<String>()
        try {
            TestBackendServer { request ->
                requestPaths += request.path.orEmpty()
                if (request.path?.contains("/v1/payment/users/user_auto_context/attributes") == true) {
                    attributeBodies += request.body.readUtf8()
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"requestId":"req_attributes"}""")
                } else {
                    MockResponse()
                        .setResponseCode(401)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"AUTH_ERROR","message":"Invalid API key"}}""")
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_auto_context",
                        appUserId = "user_auto_context",
                        baseUrl = backend.baseUrl,
                        options = AppActorConfiguration.Options(
                            verifyResponseSignatures = false,
                            requireResponseSignatures = false,
                            platformInfo = AppActorPlatformInfo("flutter", "0.0.8"),
                        ),
                    )
                )
                AppActor.awaitBootstrapForTests()
            }
        } finally {
            Locale.setDefault(previousLocale)
        }

        assertEquals("Expected one automatic profile context request. Requests: $requestPaths", 1, attributeBodies.size)
        val body = attributeBodies.single()
        assertTrue(body.contains("\"\$sdkVersion\""))
        assertTrue(body.contains("\"\$platform\":\"android\""))
        assertTrue(body.contains("\"\$platformFlavor\":\"flutter\""))
        assertTrue(body.contains("\"\$locale\""))
        assertTrue(body.contains("\"\$timezone\""))
        assertTrue(body.contains("\"\$deviceModel\""))
        assertTrue(body.contains("\"\$localeCountry\":\"TR\""))
        assertFalse(body.contains("appactor_install_id"))
        assertFalse(body.contains("\"\$idfv\""))
        assertFalse(body.contains("\"\$idfa\""))
    }

    @Test
    fun `configure drops numeric locale country from automatic profile context`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("es-419"))
        val attributeBodies = CopyOnWriteArrayList<String>()
        val requestPaths = CopyOnWriteArrayList<String>()
        try {
            TestBackendServer { request ->
                requestPaths += request.path.orEmpty()
                if (request.path?.contains("/v1/payment/users/user_numeric_locale/attributes") == true) {
                    attributeBodies += request.body.readUtf8()
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"requestId":"req_attributes"}""")
                } else {
                    MockResponse()
                        .setResponseCode(401)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"AUTH_ERROR","message":"Invalid API key"}}""")
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_numeric_locale",
                        appUserId = "user_numeric_locale",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
                AppActor.awaitBootstrapForTests()
            }
        } finally {
            Locale.setDefault(previousLocale)
        }

        assertEquals("Expected one automatic profile context request. Requests: $requestPaths", 1, attributeBodies.size)
        val body = attributeBodies.single()
        assertTrue(body.contains("\"\$locale\":\"es-419\""))
        assertFalse(body.contains("\"\$localeCountry\""))
    }

    @Test
    fun `app actor options expose wrapper safe startup knobs while preserving defaults`() {
        val defaults = AppActorOptions().toLegacyOptions()
        assertNull(defaults.platformInfo)

        val customized = AppActorOptions(
            platformInfo = AppActorPlatformInfo("flutter", "0.1.1"),
        ).toLegacyOptions()

        assertEquals(AppActorPlatformInfo("flutter", "0.1.1"), customized.platformInfo)
    }

    @Test
    fun `configure debug event is emitted through log handler`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val logs = mutableListOf<Triple<String, String, String>>()
        AppActor.setLogHandler { level, message, category, _ ->
            logs += Triple(level, message, category)
        }
        try {
            stubBackend().use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_log_handler",
                        appUserId = "user_log_handler",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
            }
        } finally {
            AppActor.setLogHandler(null)
        }

        assertTrue(
            logs.any { (level, message, category) ->
                level == "info" &&
                    category == "Lifecycle" &&
                    message.contains("configured") &&
                    message.contains("AppActor configured.")
            }
        )
        assertFalse(logs.any { (_, message, _) -> message.contains("user_log_handler") })
    }

    @Test
    fun `configure seeds explicit app user id into identity storage`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        preferences.edit().clear().apply()

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = "user_android_123",
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals("user_android_123", preferences.getString("appactor_billing_app_user_id", null))
            assertNotNull(preferences.getString("appactor_billing_install_id", null))
        }
    }

    @Test
    fun `configure preserves explicit non empty app user id formatting`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        val explicitAppUserId = " user_android_123 "
        preferences.edit().clear().apply()

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    appUserId = explicitAppUserId,
                    baseUrl = backend.baseUrl,
                    options = testOptionsForLocalBackend(),
                )
            )

            assertEquals(explicitAppUserId, AppActor.appUserId)
            assertEquals(explicitAppUserId, preferences.getString("appactor_billing_app_user_id", null))
        }
    }

    @Test
    fun `configure clears stale unverified cache when verification is enabled`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diskStore = AppActorCacheDiskStore(context)
        diskStore.save(
            entry = AppActorCacheEntry(
                payload = """{"offerings":[]}""",
                eTag = "\"etag_123\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = false,
            ),
            resource = AppActorCacheResource.Offerings,
        )

        stubBackend().use { backend ->
            AppActor.configure(
                AppActorConfiguration(
                    context = context,
                    apiKey = "pk_test_123",
                    baseUrl = backend.baseUrl,
                    options = AppActorConfiguration.Options(
                        verifyResponseSignatures = true,
                        requireResponseSignatures = false,
                    ),
                )
            )

            assertNull(AppActorCacheDiskStore(context).load(AppActorCacheResource.Offerings))
        }
    }

    @Test
    fun `reset clears persisted identity cache queue and ledger state`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")

        stubBackend().use { backend ->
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

        preferences.edit()
            .putString("appactor_billing_server_user_id", "server_user_123")
            .putString("appactor_billing_last_request_id", "req_123")
            .apply()

        AppActorCacheDiskStore(context).save(
            entry = AppActorCacheEntry(
                payload = """{"customer":{}}""",
                eTag = "\"etag_customer\"",
                cachedAtMillis = System.currentTimeMillis(),
                responseVerified = true,
            ),
            resource = AppActorCacheResource.Customer("user_android_123"),
        )
        AppActorAtomicJsonReceiptQueueStore(context).upsert(queueItem())
        AppActorAtomicJsonPostedLedgerStore(context).markPosted("google:purchase:token_123")

        AppActor.reset()

        assertNull(preferences.getString("appactor_billing_app_user_id", null))
        assertNull(preferences.getString("appactor_billing_server_user_id", null))
        assertNull(preferences.getString("appactor_billing_last_request_id", null))
        assertNotNull(preferences.getString("appactor_billing_install_id", null))
        assertTrue(AppActorAtomicJsonReceiptQueueStore(context).snapshot().isEmpty())
        assertTrue(AppActorAtomicJsonPostedLedgerStore(context).snapshot().isEmpty())
        assertFalse(File(context.cacheDir, "appactor/http-cache").exists())
        assertFalse(File(context.noBackupFilesDir, "appactor/http-cache").exists())
    }

    @Test
    fun `configure clears legacy server user id state`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.appActorPreferences("appactor_identity")
        preferences.edit()
            .putString("appactor_billing_server_user_id", "legacy_server_user_123")
            .apply()

        stubBackend().use { backend ->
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

        assertNull(preferences.getString("appactor_billing_server_user_id", null))
    }

}
