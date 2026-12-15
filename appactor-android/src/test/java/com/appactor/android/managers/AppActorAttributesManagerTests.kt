package com.appactor.android.managers

import com.appactor.android.storage.appActorPreferences
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.api.AppActor
import com.appactor.android.api.TestBackendServer
import com.appactor.android.api.jsonResponse
import com.appactor.android.api.resetApiTestState
import com.appactor.android.api.testOptionsForLocalBackend
import com.appactor.android.backend.client.AppActorHttpBackendClient
import com.appactor.android.backend.client.AppActorBackendClient
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorBackendHttpResponse
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import com.appactor.android.backend.dto.AppActorBackendErrorDTO
import com.appactor.android.backend.dto.AppActorAttributesPatchRequestDTO
import com.appactor.android.backend.dto.AppActorCustomerEnvelopeDTO
import com.appactor.android.backend.dto.AppActorExperimentAssignmentEnvelopeDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleReceiptResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleRestoreResponseDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncRequestDTO
import com.appactor.android.backend.dto.AppActorGoogleSyncResponseDTO
import com.appactor.android.backend.dto.AppActorIdentifyRequestDTO
import com.appactor.android.backend.dto.AppActorIntegrationIdentifierRequestDTO
import com.appactor.android.backend.dto.AppActorLoginRequestDTO
import com.appactor.android.backend.dto.AppActorLoginResponseDTO
import com.appactor.android.backend.dto.AppActorOfferingsEnvelopeDTO
import com.appactor.android.backend.dto.AppActorRemoteConfigsEnvelopeDTO
import com.appactor.android.models.AppActorAttributeReservedKeys
import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttribution
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorIntegrationIdentifier
import com.appactor.android.models.AppActorPlatformInfo
import com.appactor.android.storage.AppActorAttributeQueueStore
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.AppActorQueuedAttributeMutation
import com.appactor.android.storage.AppActorSharedPrefsAttributeQueueStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

// Robolectric, because the paths that drop a rejected write log a warning through android.util.Log.
@RunWith(RobolectricTestRunner::class)
class AppActorAttributesManagerTests {
    @Test
    fun oneAccountsCustomWritesCannotDelayAnotherAccountsConsent() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val backend = FakeAttributesBackendClient()
        val custom = mapOf("tier" to JsonPrimitive("v"))
        store.save("first", AppActorQueuedAttributeMutation(
            attributes = custom + (AppActorAttributeReservedKeys.limitAdTracking to JsonPrimitive("true")),
            unsetIntegrationIdentifiers = listOf("gps_adid", "fire_adid"),
        ))
        for (user in listOf("second", "third")) {
            store.save(user, AppActorQueuedAttributeMutation(attributes = custom + consents))
        }
        manager(backend, store).flushPendingForAllUsers()
        val sent = backend.patchRequests.map { it.second.attributes.keys }
        assertEquals(listOf(setOf(AppActorAttributeReservedKeys.limitAdTracking), consents.keys, consents.keys), sent.take(3))
        assertEquals(List(3) { custom.keys }, sent.drop(3))
        assertTrue(store.pendingAppUserIds().isEmpty())
    }

    @Test
    fun singleDeletesCannotEvictPendingConsentDeletes() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val manager = manager(FakeAttributesBackendClient(failMutations = true), store)
        store.save("u", AppActorQueuedAttributeMutation(unsetAttributes = consents.keys.toList()))
        repeat(101) { manager.unsetAttribute("u", "field$it") }
        val deletes = store.load("u")!!.unsetAttributes
        assertEquals(100, deletes.size)
        assertTrue(deletes.containsAll(consents.keys))
        assertEquals("field100", deletes.last())
    }

    @Test
    fun consentUnsetsSurviveSingleUserOverflowAndAnonymousMerge() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val backend = FakeAttributesBackendClient(failMutations = true)
        val manager = manager(backend, store)
        store.save("target", AppActorQueuedAttributeMutation(unsetAttributes = consents.keys.toList()))
        manager.setAttributes("anon", (0..105).associate { "field$it" to null })
        manager.moveQueuedMutations("anon", "target")
        assertEquals(100, store.load("target")!!.unsetAttributes.size)
        assertTrue(store.load("target")!!.unsetAttributes.containsAll(consents.keys))
    }

    private val consents = listOf(
        AppActorAttributeReservedKeys.adUserData,
        AppActorAttributeReservedKeys.adPersonalization,
        AppActorAttributeReservedKeys.tcString,
    ).associateWith { JsonPrimitive("false") }

    @Test
    fun offlineConsentSurvivesCapacityAndFold() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        val updates = (0..105).associate { "k$it" to AppActorAttributeValue.string("v") }
        store.save("u", AppActorQueuedAttributeMutation(attributes = consents))
        manager.setAttributes("u", updates)
        assertEquals(100, store.load("u")!!.attributes.size)
        assertTrue(store.load("u")!!.attributes.keys.containsAll(consents.keys))
        store.save("dest", AppActorQueuedAttributeMutation(attributes = consents))
        manager.setAttributes("anon", updates)
        manager.moveQueuedMutations("anon", "dest")
        assertTrue(store.load("dest")!!.attributes.keys.containsAll(consents.keys))
    }

    @Test
    fun consentSurvivesUserLimitAndRelaunch() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppActorSharedPrefsAttributeQueueStore(context, "pk_consent")
        repeat(12) { store.save("a$it", AppActorQueuedAttributeMutation(attributes = consents)) }
        repeat(12) { store.save("z$it", AppActorQueuedAttributeMutation(attributes = mapOf("k" to JsonPrimitive("v")))) }
        val next = AppActorSharedPrefsAttributeQueueStore(context, "pk_consent")
        repeat(12) { assertEquals(consents, next.load("a$it")?.attributes) }
        assertEquals(8, next.pendingAppUserIds().count { it.startsWith("z") })
    }

    @Test
    fun newestRegularUserWinsOverAlphabeticalOrder() {
        val store = AppActorSharedPrefsAttributeQueueStore(ApplicationProvider.getApplicationContext(), "pk_order")
        val mutation = AppActorQueuedAttributeMutation(attributes = mapOf("k" to JsonPrimitive("v")))
        store.save("z", mutation)
        repeat(8) { store.save("a$it", mutation) }
        assertNull(store.load("z"))
        assertNotNull(store.load("a0"))
    }

    @Test
    fun flushPrioritizesLatThenConsentThenCustomWrites() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val backend = FakeAttributesBackendClient()
        val custom = mapOf("k" to JsonPrimitive("v"))
        store.save("a", AppActorQueuedAttributeMutation(attributes = custom))
        store.save("b", AppActorQueuedAttributeMutation(attributes = custom + consents))
        store.save("c", AppActorQueuedAttributeMutation(
            attributes = mapOf(AppActorAttributeReservedKeys.limitAdTracking to JsonPrimitive("true")),
            unsetIntegrationIdentifiers = listOf("gps_adid", "fire_adid"),
        ))
        manager(backend, store).flushPendingForAllUsers()
        assertEquals(listOf("c", "b", "b", "a"), backend.patchRequests.map { it.first })
        assertEquals(consents, backend.patchRequests[1].second.attributes)
    }

    @Test
    fun foldedAdOwnersDoNotConsumeTwoSlots() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val id = "12345678-1234-1234-1234-123456789abc"
        val manager = manager(FakeAttributesBackendClient(), store, advertisingIdProvider = { AdvertisingInfo(id, false) })
        repeat(6) {
            manager.setIntegrationIdentifier("anon$it", "gaid", id)
            manager.moveQueuedMutations("anon$it", "user$it")
        }
        assertEquals((0..5).map { "user$it" }, store.advertisingUsers)
    }

    @Test
    fun failedAdAttemptDoesNotEvictConfirmedOwners() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        val owners = (0..6).map { "user$it" }
        store.advertisingUsers = owners
        val id = "12345678-1234-1234-1234-123456789abc"
        val backend = FakeAttributesBackendClient(failMutations = true)
        manager(backend, store, advertisingIdProvider = { AdvertisingInfo(id, false) })
            .setIntegrationIdentifier("offline", "gaid", id)
        assertTrue(store.advertisingUsers.containsAll(owners))
    }

    @Test
    fun firstDurableOptOutWriteCoversAllOwners() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppActorSharedPrefsAttributeQueueStore(context, "pk_interrupted")
        val owners = listOf("alice", "bob")
        store.advertisingUsers = owners
        val interrupted = object : AppActorAttributeQueueStore by store {
            override fun save(appUserId: String, mutation: AppActorQueuedAttributeMutation?) {
                store.save(appUserId, mutation)
                error("Process interrupted immediately after first regular save")
            }
        }
        val backend = FakeAttributesBackendClient(failMutations = true)
        runCatching {
            manager(backend, interrupted, advertisingIdProvider = { AdvertisingInfo(null, true) })
                .collectDeviceIdentifiers("current")
        }
        val next = AppActorSharedPrefsAttributeQueueStore(context, "pk_interrupted")
        for (user in owners + "current") assertTrue(user, next.load(user)?.revokesAdvertising == true)
    }

    @Test
    fun allRevocationsSurviveOfflineRelaunchAndQueueChurn() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppActorSharedPrefsAttributeQueueStore(context, "pk_latretry")
        val owners = (0..11).map { "user$it" }
        store.advertisingUsers = owners
        val backend = FakeAttributesBackendClient(failMutations = true)
        manager(backend, store, advertisingIdProvider = { AdvertisingInfo(null, true) })
            .collectDeviceIdentifiers("current")
        repeat(18) { store.save("new$it", AppActorQueuedAttributeMutation(attributes = mapOf("k" to JsonPrimitive("v")))) }
        val next = AppActorSharedPrefsAttributeQueueStore(context, "pk_latretry")
        backend.failMutations = false
        manager(backend, next).flushPendingForAllUsers()
        assertEquals((owners + "current").toSet(), backend.integrationDeleteRequests.map { it.first }.toSet())
        assertTrue(next.advertisingUsers.isEmpty())
    }


    @Test
    fun `queued attribute writes coalesce before a later successful flush`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("platinum"))
        manager.unsetAttribute("user_a", "old_key")

        assertNotNull(store.load("user_a"))

        backend.failMutations = false
        manager.flushPending("user_a")

        assertEquals(1, backend.patchRequests.size)
        assertEquals("user_a", backend.patchRequests.single().first)
        assertEquals(JsonPrimitive("platinum"), backend.patchRequests.single().second.attributes["tier"])
        assertEquals(listOf("old_key"), backend.deleteRequests.map { it.second })
        assertNull(store.load("user_a"))
    }

    @Test
    fun `nullable custom attribute values are routed as unsets`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setAttributes(
            appUserId = "user_a",
            attributes = mapOf(
                "tier" to AppActorAttributeValue.string("gold"),
                "old_key" to null,
            ),
        )

        assertEquals(JsonPrimitive("gold"), backend.patchRequests.single().second.attributes["tier"])
        assertEquals(listOf("old_key"), backend.deleteRequests.map { it.second })
    }

    @Test
    fun `flushPending only sends mutations for the requested app user id`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_old", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_new", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        manager.flushPending("user_new")

        assertEquals(listOf("user_new"), backend.patchRequests.map { it.first })
        assertNotNull(store.load("user_old"))
        assertNull(store.load("user_new"))
    }

    @Test
    fun `reserved helper writes dollar key attributes`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setReservedString("user_a", AppActorAttributeReservedKeys.email, "hello@appactor.com")

        assertEquals(
            JsonPrimitive("hello@appactor.com"),
            backend.patchRequests.single().second.attributes["\$email"],
        )
    }

    @Test
    fun `reserved helper rejects unknown dollar keys before queueing`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        val error = runCatching {
            manager.setReservedString("user_a", "\$notARealReservedKey", "value")
        }.exceptionOrNull()

        assertEquals(IllegalArgumentException::class.java, error?.javaClass)
        assertNull(store.load("user_a"))
        assertEquals(0, backend.patchRequests.size)
    }

    @Test
    fun `collectAutomaticProfileContext writes backend canonical system keys without identifiers`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.collectAutomaticProfileContext("user_a")

        val attributes = backend.patchRequests.single().second.attributes
        assertEquals(JsonPrimitive("4294967297"), attributes["\$appBuild"])
        assertEquals(JsonPrimitive(Build.MANUFACTURER), attributes["\$manufacturer"])
        assertEquals(JsonPrimitive(Build.ID), attributes["\$osBuild"])
        assertEquals(JsonPrimitive(Build.VERSION.SDK_INT.toString()), attributes["\$osApiLevel"])
        assertEquals(JsonPrimitive("com.appactor.test"), attributes["\$bundleId"])
        assertNotNull(attributes["\$locale"])
        assertEquals(JsonPrimitive("android"), attributes["\$platform"])
        assertEquals(JsonPrimitive("flutter"), attributes["\$platformFlavor"])
        assertEquals(JsonPrimitive("0.0.8"), attributes["\$platformVersion"])
        assertNotNull(attributes["\$timezone"])
        assertEquals(JsonPrimitive("1.2.3"), attributes["\$appVersion"])
        assertEquals(JsonPrimitive("TR"), attributes["\$localeCountry"])
        assertEquals(null, attributes["\$storefrontCountry"])
        assertEquals(null, attributes["\$appactorInstallId"])
        assertEquals(null, attributes["\$androidPackageName"])
        assertEquals(0, backend.integrationRequests.size)
    }

    @Test
    fun `collectAutomaticProfileContext drops non alpha2 locale country`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(
            backend,
            InMemoryAttributeQueueStore(),
            countryProvider = { "419" },
        )

        manager.collectAutomaticProfileContext("user_a")

        val attributes = backend.patchRequests.single().second.attributes
        assertEquals(JsonPrimitive("android"), attributes["\$platform"])
        assertEquals(null, attributes["\$localeCountry"])
    }

    @Test
    fun `collectAutomaticProfileContext drops queued context after permanent backend failure`() = runBlocking {
        val backend = FakeAttributesBackendClient(permanentMutationStatus = 404)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.collectAutomaticProfileContext("user_a")

        assertNull(store.load("user_a"))
        assertEquals(0, backend.patchRequests.size)

        backend.permanentMutationStatus = null
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        assertEquals(JsonPrimitive("gold"), backend.patchRequests.single().second.attributes["tier"])
        assertNull(store.load("user_a"))
    }

    @Test
    fun `collectAutomaticProfileContext skips redundant write when device context unchanged`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.collectAutomaticProfileContext("user_a")
        manager.collectAutomaticProfileContext("user_a")

        // Second launch with identical device context must not issue another PATCH.
        assertEquals(1, backend.patchRequests.size)
    }

    @Test
    fun `collectAutomaticProfileContext resends when a device attribute changes`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        var country = "TR"
        val manager = manager(backend, InMemoryAttributeQueueStore(), countryProvider = { country })

        manager.collectAutomaticProfileContext("user_a")
        country = "US"
        manager.collectAutomaticProfileContext("user_a")

        assertEquals(2, backend.patchRequests.size)
        assertEquals(JsonPrimitive("US"), backend.patchRequests.last().second.attributes["\$localeCountry"])
    }

    @Test
    fun `collectAutomaticProfileContext resends after a transient failure`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val manager = manager(backend, InMemoryAttributeQueueStore())

        // First launch fails transiently: nothing delivered, so the fingerprint is not stored.
        manager.collectAutomaticProfileContext("user_a")
        assertEquals(0, backend.patchRequests.size)

        // Next launch must re-attempt (not skipped) and now succeed.
        backend.failMutations = false
        manager.collectAutomaticProfileContext("user_a")
        assertEquals(1, backend.patchRequests.size)
    }

    @Test
    fun `ad ID needs a real UUID and tracking enabled`() {
        assertNull(PlayDeviceIdentifiers.advertisingId(true) { error("read while limited") })
        assertNull(PlayDeviceIdentifiers.advertisingId(false) { "00000000-0000-0000-0000-000000000000" })
        assertNull(PlayDeviceIdentifiers.advertisingId(false) { "bad-id" })
        val play = PlayDeviceIdentifiers(ApplicationProvider.getApplicationContext())
        assertNull(play.advertisingId())
        assertNull(play.appSetId())
    }

    @Test
    fun `only explicit collection reads Play identifiers off the caller thread`() = runBlocking {
        val caller = Thread.currentThread()
        val backend = FakeAttributesBackendClient()
        val id = "12345678-1234-1234-1234-123456789abc"
        var reads = 0
        val manager = manager(backend, InMemoryAttributeQueueStore(),
            advertisingIdProvider = {
                assertTrue(Thread.currentThread() !== caller)
                reads++
                AdvertisingInfo(id, false)
            },
            appSetIdProvider = {
                assertTrue(Thread.currentThread() !== caller)
                reads++
                "app-set"
            },
        )
        manager.collectAutomaticProfileContext("u")
        assertEquals(0, reads)
        manager.collectDeviceIdentifiers("u")
        assertEquals(3, reads) // One App Set read, two ad preference checks around delivery.
        assertEquals(2, backend.patchRequests.size)
        assertEquals(JsonPrimitive("false"), backend.patchRequests.last().second.attributes[AppActorAttributeReservedKeys.limitAdTracking])
        assertEquals(mapOf("appactor_install_id" to "appactor-install-test", "app_set_id" to "app-set", "gps_adid" to id),
            backend.integrationRequests.associate { it.second.type to it.second.value })
    }

    @Test
    fun `deep link saves only valid IDs and UTMs for one identity`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())
        manager.collectAttributionFromUrl("u", AttributionUrl.parse("app://open?ttclid=&gclid=%0A&fbclid=%ZZ&gbraid=${"x".repeat(256)}#?gclid=x"))
        assertTrue(backend.attributionRequests.isEmpty())
        manager.collectAttributionFromUrl("u", AttributionUrl.parse("app://open?ttclid=t&gclid=g&gclid=later&gbraid=b&wbraid=w&fbclid=f" +
            "&utm_source=shop&utm_medium=cpc&utm_campaign=Big+Sale&utm_term=caf%C3%A9&utm_content=ad&utm_id=42&ip=ignored"))
        val request = backend.attributionRequests.single().second
        assertEquals("deep_link", request.provider)
        assertEquals("shop", request.source)
        assertEquals("shop", request.network)
        assertEquals("shop", request.providerName)
        assertEquals("cpc", request.medium)
        assertEquals("Big Sale", request.campaign)
        assertEquals("café", request.keyword)
        assertEquals("ad", request.creative)
        assertEquals("42", request.campaignId)
        assertEquals("t", request.clickId)
        assertEquals(mapOf("fbclid" to JsonPrimitive("f")), request.metadata)
        val ids = backend.integrationRequests.associate { it.second.type to it.second.value }
        assertTrue(ids.getValue("fbc").matches(Regex("fb\\.1\\.\\d{13}\\.f")))
        assertEquals(mapOf("ttclid" to "t", "gclid" to "g", "gbraid" to "b", "wbraid" to "w"), ids - "fbc")
        assertEquals("fb.1.123.f", AttributionUrl.identifiers(mapOf("fbclid" to "f"), 123)["fbc"])
    }

    @Test
    fun `empty links are safe before configuration and parser respects boundaries`() = runBlocking {
        AppActor.collectAttributionFromUrl("app://open?ignored=x")
        val fields = AttributionUrl.parse("app://o?fbclid=f&utm_campaign=🔥&utm_medium=%EF%BB%BF&utm_term=%E2%80%8B&utm_content=\uD800")
        assertEquals(mapOf("fbclid" to "f", "utm_campaign" to "🔥"), fields)
        assertEquals("f", AttributionUrl.attribution(fields).clickId)
        assertEquals("g", AttributionUrl.attribution(AttributionUrl.parse("app://o?wbraid=w&gbraid=b&gclid=g")).clickId)
        for ((key, size) in mapOf("utm_source" to 64, "utm_id" to 120, "gclid" to 255)) {
            val link = "app://o?$key=" + "x".repeat(size)
            assertEquals(size, AttributionUrl.parse(link)[key]?.length)
            assertTrue(AttributionUrl.parse(link + "x").isEmpty())
        }
        val link = "app://o?gclid=g#".padEnd(8192, 'x')
        assertEquals("g", AttributionUrl.parse(link)["gclid"])
        assertTrue(AttributionUrl.parse(link + "x").isEmpty())
    }

    @Test
    fun `an unset or identity change during the GAID lookup invalidates the result`() = runBlocking {
        for (unset in listOf(true, false)) {
            val backend = FakeAttributesBackendClient()
            val store = InMemoryAttributeQueueStore()
            val started = CompletableDeferred<Unit>()
            val resume = java.util.concurrent.CountDownLatch(1)
            var current = true
            val manager = manager(backend, store, advertisingIdProvider = {
                started.complete(Unit)
                resume.await()
                AdvertisingInfo("12345678-1234-1234-1234-123456789abc", false)
            })
            val collecting = async { manager.collectDeviceIdentifiers("u") { current } }
            try {
                withTimeout(5_000) { started.await() }
                if (unset) manager.unsetIntegrationIdentifier("u", "gps_adid") else current = false
            } finally {
                resume.countDown()
            }
            collecting.await()
            assertTrue(backend.integrationRequests.none { it.second.type == "gps_adid" })
            if (unset) assertEquals("gps_adid", backend.integrationDeleteRequests.single().second)
            assertNull(store.load("u"))
        }
    }

    @Test
    fun `cancelling collection interrupts IPC and a failed GAID post is not replayed`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val started = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val manager = manager(backend, store, advertisingIdProvider = {
            started.complete(Unit)
            try {
                Thread.sleep(10_000)
            } finally {
                interrupted.complete(Unit)
            }
            null
        })
        val collecting = async { manager.collectDeviceIdentifiers("u") }
        withTimeout(5_000) { started.await() }
        collecting.cancelAndJoin()
        assertTrue(interrupted.isCompleted)
        val offline = manager(backend, store, advertisingIdProvider = {
            backend.failMutations = true
            AdvertisingInfo("12345678-1234-1234-1234-123456789abc", false)
        })
        offline.collectDeviceIdentifiers("u")
        assertEquals(JsonPrimitive("false"), store.load("u")?.attributes?.get(AppActorAttributeReservedKeys.limitAdTracking))
        assertTrue(store.load("u")?.integrationIdentifiers?.containsKey("gps_adid") == false)
        backend.failMutations = false
        offline.flushPending("u")
        assertTrue(backend.integrationRequests.none { it.second.type == "gps_adid" })
    }

    @Test
    fun `collectDeviceIdentifiers keeps manual integration id path`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.collectDeviceIdentifiers("user_a")

        val attributes = backend.patchRequests.single().second.attributes
        assertEquals(JsonPrimitive("android"), attributes["\$platform"])
        assertEquals(JsonPrimitive("TR"), attributes["\$localeCountry"])
        assertEquals("appactor_install_id", backend.integrationRequests.single().second.type)
    }

    @Test
    fun `nullable integration identifier clears existing identifier`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setIntegrationIdentifier("user_a", "firebase_app_instance_id", "fid-1")
        manager.setIntegrationIdentifier("user_a", "firebase_app_instance_id", null)

        assertEquals("fid-1", backend.integrationRequests.single().second.value)
        assertEquals(listOf("firebase_app_instance_id"), backend.integrationDeleteRequests.map { it.second })
    }

    @Test
    fun `setIntegrationIdentifier supports enum and string types and clears on null`() = runBlocking {
        resetApiTestState()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val agents = CopyOnWriteArrayList<String?>()
        val integrationCalls = CopyOnWriteArrayList<Triple<String, String, String>>()
        try {
            TestBackendServer { request ->
                val path = request.path.orEmpty()
                when {
                    path.contains("/integration-identifiers") -> {
                        agents += request.getHeader("User-Agent")
                        integrationCalls += Triple(
                            request.method.orEmpty(),
                            path,
                            request.body.readUtf8(),
                        )
                        MockResponse().setResponseCode(204)
                    }
                    path.contains("/attributes") -> {
                        jsonResponse("""{"requestId":"req_attr"}""")
                    }
                    else -> {
                        MockResponse()
                            .setResponseCode(401)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"error":{"code":"AUTH_ERROR","message":"Invalid API key"}}""")
                    }
                }
            }.use { backend ->
                AppActor.configure(
                    AppActorConfiguration(
                        context = context,
                        apiKey = "pk_test_integration_ids",
                        appUserId = "user_int",
                        baseUrl = backend.baseUrl,
                        options = testOptionsForLocalBackend(),
                    )
                )
                AppActor.awaitBootstrapForTests()

                AppActor.shared.setIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId, "af_123")
                AppActor.shared.setIntegrationIdentifier("custom_partner_id", "cp_456")
                AppActor.shared.setIntegrationIdentifier(AppActorIntegrationIdentifier.AppsFlyerId, null)
                AppActor.shared.unsetIntegrationIdentifier("custom_partner_id")
            }
        } finally {
            resetApiTestState()
        }

        assertEquals(4, integrationCalls.size)
        assertEquals("POST", integrationCalls[0].first)
        assertEquals("/v1/payment/users/user_int/integration-identifiers", integrationCalls[0].second)
        assertEquals(4, agents.size)
        assertTrue(agents.all { ua ->
            ua != null && ua.startsWith("Dalvik/2.1.0 (Linux; U; Android ") && ua.contains(") AppActor-Android/") &&
                ua.length <= 512 && ua.all { it in ' '..'~' }
        })
        assertEquals(true, integrationCalls[0].third.contains("\"type\":\"appsflyer_id\""))
        assertEquals(true, integrationCalls[0].third.contains("\"value\":\"af_123\""))

        assertEquals("POST", integrationCalls[1].first)
        assertEquals("/v1/payment/users/user_int/integration-identifiers", integrationCalls[1].second)
        assertEquals(true, integrationCalls[1].third.contains("\"type\":\"custom_partner_id\""))
        assertEquals(true, integrationCalls[1].third.contains("\"value\":\"cp_456\""))

        assertEquals("DELETE", integrationCalls[2].first)
        assertEquals("/v1/payment/users/user_int/integration-identifiers/appsflyer_id", integrationCalls[2].second)

        assertEquals("DELETE", integrationCalls[3].first)
        assertEquals("/v1/payment/users/user_int/integration-identifiers/custom_partner_id", integrationCalls[3].second)
    }

    @Test
    fun `attribution request keeps custom provider with canonical acquisition fields`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.updateAttribution(
            "user_a",
            AppActorAttribution(
                provider = "custom",
                providerName = "facebook",
                network = "facebook",
                source = "facebook",
                campaignName = "spring_sale",
                campaign = "spring_sale",
            ),
        )

        val request = backend.attributionRequests.single().second
        assertEquals("custom", request.provider)
        assertEquals("facebook", request.providerName)
        assertEquals("facebook", request.network)
        assertEquals("facebook", request.source)
        assertEquals("spring_sale", request.campaignName)
        assertEquals("spring_sale", request.campaign)
    }

    @Test
    fun `attribution updates remain queued when offline and flush later`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.updateAttribution(
            "user_a",
            AppActorAttribution(
                provider = "custom",
                source = "facebook",
                campaign = "spring_sale",
            ),
        )

        val queued = store.load("user_a")
        assertNotNull(queued)
        assertEquals("custom", queued?.attribution?.provider)
        assertEquals(0, backend.attributionRequests.size)

        backend.failMutations = false
        manager.flushPending("user_a")

        val request = backend.attributionRequests.single().second
        assertEquals("custom", request.provider)
        assertEquals("facebook", request.source)
        assertEquals("spring_sale", request.campaign)
        assertNull(store.load("user_a"))
    }

    @Test
    fun `flushPendingForAllUsers drains previous identity buckets`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_old", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_new", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        manager.flushPendingForAllUsers()

        assertEquals(listOf("user_new", "user_old"), backend.patchRequests.map { it.first }.sorted())
        assertNull(store.load("user_old"))
        assertNull(store.load("user_new"))
    }

    @Test
    fun `a rejected attribute is dropped and the keys sent with it are delivered`() = runBlocking {
        val backend = FakeAttributesBackendClient(rejectedAttributeKeys = setOf("bad"))
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttributes(
            "user_a",
            mapOf(
                "a" to AppActorAttributeValue.string("1"),
                "bad" to AppActorAttributeValue.string("2"),
                "c" to AppActorAttributeValue.string("3"),
            ),
        )

        // [a, bad, c] -> [a, bad] + [c] -> [a] + [bad]: only the bad key is lost.
        assertEquals(setOf("a", "c"), backend.patchRequests.flatMap { it.second.attributes.keys }.toSet())
        assertEquals(5, backend.patchAttempts)
        assertNull(store.load("user_a"))

        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        assertEquals(setOf("tier"), backend.patchRequests.last().second.attributes.keys)
    }

    @Test
    fun `an empty number array reaches the PATCH with its type`() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore())

        manager.setAttribute("user_a", "owned_level_ids", AppActorAttributeValue.numberArray(emptyList()))

        assertEquals(
            JsonObject(mapOf("value" to JsonArray(emptyList()), "valueType" to JsonPrimitive("number_array"))),
            backend.patchRequests.single().second.attributes["owned_level_ids"],
        )
    }

    @Test
    fun `an attribute flush failure that is not the payload keeps the queue and throws`() = runBlocking {
        val backend = FakeAttributesBackendClient(permanentMutationStatus = 401)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        val failure = runCatching {
            manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(JsonPrimitive("gold"), store.load("user_a")?.attributes?.get("tier"))
    }

    @Test
    fun `updateAttribution drops permanently rejected payload and keeps queue unblocked`() = runBlocking {
        val backend = FakeAttributesBackendClient().apply { attributionFailures += 400 }
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.updateAttribution(
            "user_a",
            AppActorAttribution(provider = "custom", adName = "rejected_ad"),
        )

        assertNull(store.load("user_a"))
        assertEquals(0, backend.attributionRequests.size)

        manager.updateAttribution(
            "user_a",
            AppActorAttribution(provider = "custom", source = "facebook", campaign = "spring_sale"),
        )

        val request = backend.attributionRequests.single().second
        assertEquals("custom", request.provider)
        assertEquals("facebook", request.source)
        assertEquals("spring_sale", request.campaign)
        assertNull(store.load("user_a"))
    }

    @Test
    fun `a flush that ends after a reset writes nothing back`() = runBlocking {
        val store = InMemoryAttributeQueueStore()
        lateinit var manager: AppActorAttributesManager
        val backend = FakeAttributesBackendClient(onAttributionPosted = { manager.clearQueue() })
        manager = manager(backend, store)

        manager.updateAttribution("user_a", AppActorAttribution(provider = "custom", source = "facebook"))

        assertNull(store.load("user_a"))
    }

    @Test
    fun `a manager from before a reset sends nothing the next session queued`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val oldManager = manager(backend, store)
        oldManager.clearQueue()
        // The next session, configured with the same app user id, queues a write while offline.
        manager(backend, store).setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))

        backend.failMutations = false
        oldManager.flushPending("user_a")

        assertEquals(0, backend.patchRequests.size)
        assertNotNull(store.load("user_a"))
    }

    @Test
    fun `one user's failed flush does not hold back the other users`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        backend.failingUsers = mapOf("user_a" to 404)
        val failure = runCatching { manager.flushPendingForAllUsers() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("user_b"), backend.patchRequests.map { it.first })
        assertNotNull(store.load("user_a"))
        assertNull(store.load("user_b"))
    }

    @Test
    fun `an auth failure stops the flush of all users at once`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        manager.setAttribute("user_a", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("silver"))

        backend.failMutations = false
        backend.failingUsers = mapOf("user_a" to 401)
        val attemptsBefore = backend.patchAttempts
        val failure = runCatching { manager.flushPendingForAllUsers() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals("user_b was not tried", attemptsBefore + 1, backend.patchAttempts)
        assertNotNull(store.load("user_b"))
    }

    @Test
    fun `unsetting an attribute of a user the server does not know yet is done`() = runBlocking {
        val backend = FakeAttributesBackendClient(deleteAttributeStatus = 404)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.unsetAttribute("user_a", "tier")

        assertNull(store.load("user_a"))
    }

    @Test
    fun `moveQueuedMutations clears target stale attribution after anonymous delivery across relaunch`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsStore = AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123")
        prefsStore.clearAll()
        try {
            val backend = FakeAttributesBackendClient(failMutations = true)
            val firstLaunchManager = manager(backend, prefsStore)

            // user_b queues stale attribution while offline, and logs out.
            firstLaunchManager.updateAttribution(
                "user_b",
                AppActorAttribution(provider = "custom", campaign = "winter"),
            )
            assertEquals("winter", prefsStore.load("user_b")?.attribution?.campaign)

            // Device comes online as anon_a and delivers newer attribution.
            backend.failMutations = false
            firstLaunchManager.updateAttribution(
                "anon_a",
                AppActorAttribution(provider = "custom", campaign = "summer"),
            )
            assertEquals(setOf("anon_a"), prefsStore.loadDeliveredAttributionUserIds())

            // App relaunches and anon_a folds into user_b.
            val relaunchedManager = manager(backend, AppActorSharedPrefsAttributeQueueStore(context, "pk_test_123"))
            relaunchedManager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")

            assertNull(prefsStore.load("user_b"))
            assertNull(prefsStore.load("anon_a"))
            assertTrue(prefsStore.loadDeliveredAttributionUserIds().isEmpty())

            val countBeforeFlush = backend.attributionRequests.size
            relaunchedManager.flushPendingForAllUsers()
            assertEquals(countBeforeFlush, backend.attributionRequests.size)
        } finally {
            prefsStore.clearAll()
        }
    }

    @Test
    fun `moveQueuedMutations preserves target attribution when anonymous attribution was permanently rejected`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.updateAttribution(
            "user_b",
            AppActorAttribution(provider = "custom", campaign = "winter"),
        )

        backend.failMutations = false
        backend.attributionFailures += 400
        manager.updateAttribution(
            "anon_a",
            AppActorAttribution(provider = "custom", adName = "rejected_ad"),
        )
        assertTrue(store.loadDeliveredAttributionUserIds().isEmpty())

        manager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")

        assertEquals("winter", store.load("user_b")?.attribution?.campaign)
        manager.flushPending("user_b")
        assertEquals("winter", backend.attributionRequests.single().second.campaign)
        assertNull(store.load("user_b"))
    }

    @Test
    fun `moveQueuedMutations propagates delivered attribution across multi-hop folds and prunes when empty`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.updateAttribution(
            "user_c",
            AppActorAttribution(provider = "custom", campaign = "autumn"),
        )

        backend.failMutations = false
        manager.updateAttribution(
            "anon_a",
            AppActorAttribution(provider = "custom", campaign = "summer"),
        )
        assertEquals(setOf("anon_a"), store.loadDeliveredAttributionUserIds())

        // Hop 1: anon_a -> user_b (user_c still holds queued autumn).
        manager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")
        assertEquals(setOf("user_b"), store.loadDeliveredAttributionUserIds())

        // Hop 2: user_b -> user_c clears autumn and prunes deliveredAttributionUserIds.
        manager.moveQueuedMutations(fromAppUserId = "user_b", toAppUserId = "user_c")
        assertNull(store.load("user_c"))
        assertTrue(store.loadDeliveredAttributionUserIds().isEmpty())
    }

    @Test
    fun `delivered attribution marker is pruned automatically when queued attributions drain`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.updateAttribution(
            "user_b",
            AppActorAttribution(provider = "custom", campaign = "winter"),
        )

        backend.failMutations = false
        manager.updateAttribution(
            "anon_a",
            AppActorAttribution(provider = "custom", campaign = "summer"),
        )
        assertEquals(setOf("anon_a"), store.loadDeliveredAttributionUserIds())

        manager.flushPending("user_b")
        assertTrue(store.loadDeliveredAttributionUserIds().isEmpty())
    }

    @Test
    fun `moveQueuedMutations merges attributes and integration identifiers with folded user precedence`() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)

        manager.setAttribute("user_b", "tier", AppActorAttributeValue.string("gold"))
        manager.setAttribute("user_b", "remove_me", AppActorAttributeValue.string("old"))
        manager.unsetAttribute("user_b", "re_added")
        manager.setIntegrationIdentifier("user_b", "appsflyer_id", "af_old")
        manager.unsetIntegrationIdentifier("user_b", "adjust_adid")

        manager.setAttribute("anon_a", "tier", AppActorAttributeValue.string("platinum"))
        manager.unsetAttribute("anon_a", "remove_me")
        manager.setAttribute("anon_a", "re_added", AppActorAttributeValue.string("fresh"))
        manager.setIntegrationIdentifier("anon_a", "appsflyer_id", "af_new")
        manager.setIntegrationIdentifier("anon_a", "adjust_adid", "adj_new")
        manager.unsetIntegrationIdentifier("anon_a", "branch_id")

        manager.moveQueuedMutations(fromAppUserId = "anon_a", toAppUserId = "user_b")

        val merged = store.load("user_b")
        assertNotNull(merged)
        assertNull(store.load("anon_a"))
        assertEquals(JsonPrimitive("platinum"), merged?.attributes?.get("tier"))
        assertEquals(JsonPrimitive("fresh"), merged?.attributes?.get("re_added"))
        assertNull(merged?.attributes?.get("remove_me"))
        assertEquals(listOf("remove_me"), merged?.unsetAttributes)
        assertEquals(mapOf("appsflyer_id" to "af_new", "adjust_adid" to "adj_new"), merged?.integrationIdentifiers)
        assertEquals(listOf("branch_id"), merged?.unsetIntegrationIdentifiers)
    }

    @Test
    fun optOutSurvivesOfflineAndNeverReplaysAdvertisingIDs() = runBlocking {
        for (type in listOf(AppActorIntegrationIdentifier.GpsAdid, AppActorIntegrationIdentifier.FireAdid)) {
            val backend = FakeAttributesBackendClient()
            val store = InMemoryAttributeQueueStore()
            val id = "12345678-1234-1234-1234-123456789abc"
            var limited = false
            val manager = manager(backend, store, advertisingIdProvider = { AdvertisingInfo(id, limited, type) })
            manager.collectDeviceIdentifiers("u")
            assertEquals(id, backend.integrationRequests.single { it.second.type == type.wireValue }.second.value)
            assertEquals(JsonPrimitive("false"), backend.patchRequests.first().second.attributes[AppActorAttributeReservedKeys.limitAdTracking])
            backend.failMutations = true
            limited = true
            manager.collectDeviceIdentifiers("u")
            val pending = requireNotNull(store.load("u"))
            assertEquals(listOf("gps_adid", "fire_adid"), pending.unsetIntegrationIdentifiers)
            assertEquals(JsonPrimitive("true"), pending.attributes[AppActorAttributeReservedKeys.limitAdTracking])
            assertTrue(id !in pending.toString())
            backend.failMutations = false
            manager.flushPending("u")
            assertEquals(listOf("u" to "gps_adid", "u" to "fire_adid"), backend.integrationDeleteRequests)
            assertEquals(1, backend.integrationRequests.count { it.second.type == type.wireValue })
            assertTrue(backend.patchRequests.any { it.second.attributes[AppActorAttributeReservedKeys.limitAdTracking] == JsonPrimitive("true") })
            assertNull(store.load("u"))
        }
    }

    @Test
    fun optOutDuringProfileDeliveryPreventsStaleAdPost() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore(), advertisingIdProvider = {
            if (backend.integrationRequests.isEmpty()) AdvertisingInfo("12345678-1234-1234-1234-123456789abc", false)
            else AdvertisingInfo(null, true)
        })
        manager.collectDeviceIdentifiers("u")
        assertEquals(listOf("u" to "gps_adid", "u" to "fire_adid"), backend.integrationDeleteRequests)
        assertTrue(backend.integrationRequests.none { it.second.type == "gps_adid" })
        assertTrue(backend.patchRequests.any { it.second.attributes[AppActorAttributeReservedKeys.limitAdTracking] == JsonPrimitive("true") })
    }

    @Test
    fun rotationOrProviderMismatchSkipsOnlyTheStaleId() = runBlocking {
        val id = "12345678-1234-1234-1234-123456789abc"
        for (fresh in listOf(
            AdvertisingInfo("22345678-1234-1234-1234-123456789abc", false),
            AdvertisingInfo(id, false, AppActorIntegrationIdentifier.FireAdid),
            AdvertisingInfo(null, false),
        )) {
            val backend = FakeAttributesBackendClient()
            val store = InMemoryAttributeQueueStore()
            store.advertisingUsers = listOf("previous")
            val manager = manager(backend, store, advertisingIdProvider = { fresh })
            manager.setIntegrationIdentifier("u", "gaid", id)
            assertTrue(backend.integrationRequests.isEmpty())
            assertTrue(backend.integrationDeleteRequests.isEmpty())
            assertTrue(backend.patchRequests.isEmpty())
            assertEquals(listOf("previous"), store.advertisingUsers)
        }
    }

    @Test
    fun manualGaidMatchesIgnoringCase() = runBlocking {
        val id = "12345678-1234-1234-1234-123456789abc"
        val backend = FakeAttributesBackendClient()
        val manager = manager(backend, InMemoryAttributeQueueStore(), advertisingIdProvider = { AdvertisingInfo(id, false) })
        manager.setIntegrationIdentifier("u", "gaid", id.uppercase())
        assertEquals(id.uppercase(), backend.integrationRequests.single().second.value)
        assertTrue(backend.integrationDeleteRequests.isEmpty())
        assertTrue(backend.patchRequests.isEmpty())
    }

    @Test
    fun unsignedRejectionsAndVerifiedConcurrentMergePreserveEachMutationForRetry() = runBlocking {
        val failures = listOf(400, 409, 413, 422).map { AppActorBackendException.Http(it) } +
            AppActorBackendException.Http(
                409, signatureVerified = true,
                error = AppActorBackendErrorDTO(message = "CONCURRENT identity merge in progress, please retry"),
            )
        val mutations = listOf(
            AppActorQueuedAttributeMutation(attributes = consents),
            AppActorQueuedAttributeMutation(attributes = mapOf("tier" to JsonPrimitive("gold"))),
            AppActorQueuedAttributeMutation(attribution = AppActorAttributionRequestDTO(provider = "partner")),
            AppActorQueuedAttributeMutation(integrationIdentifiers = mapOf("gclid" to "click")),
        )
        for (failure in failures) {
            for (pending in mutations) {
                val backend = FakeAttributesBackendClient()
                val store = InMemoryAttributeQueueStore()
                val manager = manager(backend, store)
                store.save("u", pending)
                backend.mutationError = failure
                assertTrue(!manager.flushPending("u"))
                assertEquals(pending, store.load("u"))
                backend.mutationError = null
                assertTrue(manager.flushPending("u"))
                assertNull(store.load("u"))
            }
        }
    }

    @Test
    fun onlyVerifiedNotFoundAcknowledgesAnAttributeDelete() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        backend.mutationError = AppActorBackendException.Http(404)
        manager.unsetAttribute("u", "tier")
        assertEquals(listOf("tier"), store.load("u")?.unsetAttributes)
        backend.mutationError = AppActorBackendException.Http(404, signatureVerified = true)
        assertTrue(manager.flushPending("u"))
        assertNull(store.load("u"))
    }

    @Test
    fun unsignedNotFoundDoesNotDiscardAdDeletion() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        backend.identifierDeleteError = AppActorBackendException.Http(404, signatureVerified = false)
        runCatching { manager.unsetIntegrationIdentifier("u", "gps_adid") }
        assertEquals(listOf("gps_adid"), store.load("u")?.unsetIntegrationIdentifiers)
        backend.identifierDeleteError = AppActorBackendException.Http(404, signatureVerified = true)
        manager.flushPending("u")
        assertNull(store.load("u"))
    }

    @Test
    fun newerOptOutSupersedesSlowAdvertisingLookup() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val manager = manager(backend, store, advertisingIdProvider = {
            if (started.complete(Unit)) {
                release.await()
                AdvertisingInfo("12345678-1234-1234-1234-123456789abc", false)
            } else {
                AdvertisingInfo(null, true)
            }
        })
        val old = async { manager.collectDeviceIdentifiers("u") }
        try {
            withTimeout(2000) { started.await() }
            manager.collectDeviceIdentifiers("u")
        } finally {
            release.countDown()
        }
        old.await()
        assertEquals(listOf("u" to "gps_adid", "u" to "fire_adid"), backend.integrationDeleteRequests)
        assertTrue(backend.integrationRequests.none { it.second.type == "gps_adid" })
        assertTrue(backend.patchRequests.any { it.second.attributes[AppActorAttributeReservedKeys.limitAdTracking] == JsonPrimitive("true") })
    }

    @Test
    fun manualAdvertisingIdentifiersAreNeverPersisted() = runBlocking {
        val backend = FakeAttributesBackendClient(failMutations = true)
        val store = InMemoryAttributeQueueStore()
        val manager = manager(backend, store)
        for (type in listOf("gps_adid", "fire_adid")) {
            manager.setIntegrationIdentifier("u", type, "12345678-1234-1234-1234-123456789abc")
            assertNull(store.load("u"))
        }
    }

    @Test
    fun receiptPreparationDoesNotWaitIndefinitelyForInFlightWrites() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = FakeAttributesBackendClient(onAttributionPosted = { started.complete(Unit); release.await() })
        val manager = manager(backend, InMemoryAttributeQueueStore())
        val active = async { manager.collectAttributionFromUrl("u", mapOf("gclid" to "click")) }
        try {
            withTimeout(2000) { started.await() }
            withTimeout(1000) { manager.prepareForReceipt("u", timeoutMillis = 30) }
            assertTrue(active.isActive)
        } finally {
            release.complete(Unit)
        }
        active.await()
    }

    @Test
    fun aliasesAndAttributionNeverPersistAdValuesAndOnlyOrdinaryIdsReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val key = "pk_alias"
        val prefs = context.appActorPreferences("appactor_attribute_queue_${AppActorCacheResource.apiKeyScopeHash(key)}")
        val store = AppActorSharedPrefsAttributeQueueStore(context, key)
        val backend = FakeAttributesBackendClient(failMutations = true)
        val id = "12345678-1234-1234-1234-123456789abc"
        val gps = listOf("gps_adid", "gaid", "aaid", "aifa", "google_aid", "advertising_id", "gpsAdid", "ANDROID-ADID")
        val fire = listOf("fire_adid", "amid", "fireAdid")
        val ios = listOf("idfa", "ios_ifa", "ifa")
        var type = AppActorIntegrationIdentifier.GpsAdid
        val manager = manager(backend, store, advertisingIdProvider = { AdvertisingInfo(id, false, type) })
        val aliases = gps + fire + ios
        for (alias in aliases) {
            type = if (alias in fire) AppActorIntegrationIdentifier.FireAdid else AppActorIntegrationIdentifier.GpsAdid
            manager.setIntegrationIdentifier("u", alias, id)
            assertTrue(id !in prefs.all.toString())
        }
        manager.updateAttribution("u", AppActorAttribution(
            provider = "partner",
            identifiers = aliases.associateWith { id } + mapOf(
                "adjust_adid" to "adjust", "gclid" to "click", "adid" to id, "fcm_token" to id,
            ),
            metadata = listOf("gaid", "ADID", "fcmToken").associateWith { AppActorAttributeValue.string(id) },
            observedAt = java.util.Date(123L),
        ))
        val persisted = prefs.all.toString()
        assertTrue(id !in persisted)
        assertTrue("observed_at" in persisted && "1970-01-01T00:00:00.123Z" in persisted)
        assertTrue(requireNotNull(store.load("u")?.attribution).identifiers.isEmpty())
        backend.failMutations = false
        manager(backend, AppActorSharedPrefsAttributeQueueStore(context, key)).flushPendingForAllUsers()
        assertEquals(mapOf("adjust_adid" to "adjust", "gclid" to "click"),
            backend.integrationRequests.associate { it.second.type to it.second.value })
        assertEquals("1970-01-01T00:00:00.123Z", backend.attributionRequests.single().second.observedAt)
        assertTrue(backend.attributionRequests.single().second.identifiers.isEmpty())
        for (alias in aliases) {
            type = if (alias in fire) AppActorIntegrationIdentifier.FireAdid else AppActorIntegrationIdentifier.GpsAdid
            manager.setIntegrationIdentifier("u", alias, id)
            manager.unsetIntegrationIdentifier("u", alias)
        }
        val expected = List(gps.size) { "gps_adid" } + List(fire.size) { "fire_adid" }
        assertEquals(expected, backend.integrationRequests.filter { it.second.value == id }.map { it.second.type })
        assertEquals(expected, backend.integrationDeleteRequests.map { it.second })
        assertTrue(id !in prefs.all.toString())
    }

    @Test
    fun latRevokesBothIdsForPreviousAccountsAcrossLaunchAndRetainsFailedCleanup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppActorSharedPrefsAttributeQueueStore(context, "pk_lat")
        val backend = FakeAttributesBackendClient()
        val id = "12345678-1234-1234-1234-123456789abc"
        val first = manager(backend, store, advertisingIdProvider = { AdvertisingInfo(id, false) })
        repeat(10) { first.setIntegrationIdentifier("user$it", "gaid", id) }
        assertEquals((0..9).map { "user$it" }, store.advertisingUsers)
        val relaunched = AppActorSharedPrefsAttributeQueueStore(context, "pk_lat")
        val second = manager(backend, relaunched, advertisingIdProvider = { AdvertisingInfo(null, true) })
        backend.failingUsers = mapOf("user9" to 503)
        second.collectDeviceIdentifiers("current")
        assertEquals(listOf("user9"), relaunched.advertisingUsers)
        assertTrue(relaunched.load("user9")!!.unsetIntegrationIdentifiers.containsAll(listOf("gps_adid", "fire_adid")))
        backend.failingUsers = emptyMap()
        second.flushPendingForAllUsers()
        assertTrue(relaunched.advertisingUsers.isEmpty())
        for (user in (0..9).map { "user$it" } + "current") {
            assertTrue(backend.patchRequests.any { (owner, request) ->
                owner == user && request.attributes[AppActorAttributeReservedKeys.limitAdTracking] == JsonPrimitive("true")
            })
            assertEquals(listOf("gps_adid", "fire_adid"), backend.integrationDeleteRequests.filter { it.first == user }.map { it.second })
        }
        first.setIntegrationIdentifier("another", "gaid", id)
        assertEquals(listOf("another"), relaunched.advertisingUsers)
        second.clearQueue()
        assertTrue(store.advertisingUsers.isEmpty())
    }

    @Test
    fun oneShotHttpNeverRetriesTheAdBodyAndRechecksLatOrIdAfterFailure() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = "12345678-1234-1234-1234-123456789abc"
        for (status in listOf(429, 503)) {
            val posts = CopyOnWriteArrayList<String>()
            val deletes = CopyOnWriteArrayList<String>()
            val flags = CopyOnWriteArrayList<String>()
            TestBackendServer { request ->
                val path = request.path.orEmpty()
                when {
                    request.method == "DELETE" -> deletes += path.substringAfterLast("/")
                    path.endsWith("/attributes") -> flags += request.body.readUtf8()
                    path.endsWith("/integration-identifiers") -> {
                        posts += request.body.readUtf8()
                        return@TestBackendServer MockResponse().setResponseCode(status).addHeader("Retry-After", "0")
                    }
                }
                MockResponse().setResponseCode(204)
            }.use { server ->
                val client = AppActorHttpBackendClient(AppActorConfiguration(
                    context, "pk_test", baseUrl = server.baseUrl, options = testOptionsForLocalBackend(),
                ))
                val manager = manager(client, InMemoryAttributeQueueStore(), advertisingIdProvider = {
                    when {
                        posts.isEmpty() -> AdvertisingInfo(id, false)
                        status == 429 -> AdvertisingInfo(null, true)
                        else -> AdvertisingInfo("22345678-1234-1234-1234-123456789abc", false)
                    }
                })
                manager.setIntegrationIdentifier("u", "gaid", id)
                assertTrue(id in posts.single())
                if (status == 429) {
                    assertEquals(listOf("gps_adid", "fire_adid"), deletes.toList())
                    assertTrue("true" in flags.single())
                } else {
                    assertTrue(deletes.isEmpty())
                    assertTrue(flags.isEmpty())
                }
            }
        }
    }

    @Test
    fun fullQueueKeepsBothCurrentAndOldOptOutWhileOffline() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AppActorSharedPrefsAttributeQueueStore(context, "pk_full")
        store.advertisingUsers = listOf("owner")
        val other = AppActorQueuedAttributeMutation(attributes = mapOf("tier" to JsonPrimitive("gold")))
        repeat(8) { store.save("z$it", other) }
        val backend = FakeAttributesBackendClient(failMutations = true)
        val manager = manager(backend, store, advertisingIdProvider = { AdvertisingInfo(null, true) })
        manager.collectDeviceIdentifiers("current")
        repeat(8) { store.save("new$it", other) }
        for (user in listOf("current", "owner")) assertTrue(store.load(user)!!.revokesAdvertising)
        backend.failMutations = false
        manager.flushPendingForAllUsers()
        assertEquals(4, backend.integrationDeleteRequests.size)
        assertTrue(store.advertisingUsers.isEmpty())
    }

    @Test
    fun olderStandaloneDeleteCannotSplitConcurrentRevocation() = runBlocking {
        val backend = FakeAttributesBackendClient()
        val store = InMemoryAttributeQueueStore()
        store.advertisingUsers = listOf("u")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.beforeDelete = {
            if (started.complete(Unit)) {
                release.await()
                throw AppActorBackendException.Http(400, signatureVerified = true)
            }
        }
        val manager = manager(backend, store, advertisingIdProvider = { AdvertisingInfo(null, true) })
        val unset = async { manager.unsetIntegrationIdentifier("u", "gaid") }
        withTimeout(2_000) { started.await() }
        val revoke = async { manager.collectDeviceIdentifiers("u") }
        try {
            withTimeout(2_000) {
                while (store.load("u")?.revokesAdvertising != true) kotlinx.coroutines.yield()
            }
        } finally {
            release.complete(Unit)
        }
        unset.await()
        revoke.await()
        assertEquals(listOf("u" to "gps_adid", "u" to "fire_adid"), backend.integrationDeleteRequests)
        assertTrue(store.advertisingUsers.isEmpty())
        assertNull(store.load("u"))
    }

    private fun manager(
        backend: AppActorBackendClient,
        store: AppActorAttributeQueueStore,
        advertisingIdProvider: () -> AdvertisingInfo? = { null },
        appSetIdProvider: () -> String? = { null },
        countryProvider: () -> String? = { "TR" },
    ): AppActorAttributesManager {
        val identityStore = mockk<AppActorIdentityStore>(relaxed = true)
        every { identityStore.installId } returns "appactor-install-test"
        return AppActorAttributesManager(
            backendClient = backend,
            queueStore = store,
            identityStore = identityStore,
            packageName = "com.appactor.test",
            appVersionProvider = { "1.2.3" },
            platformInfoProvider = { AppActorPlatformInfo("flutter", "0.0.8") },
            countryProvider = countryProvider,
            appBuildProvider = { "4294967297" },
            advertisingIdProvider = advertisingIdProvider,
            appSetIdProvider = appSetIdProvider,
        )
    }

    private class InMemoryAttributeQueueStore : AppActorAttributeQueueStore {
        private val mutations = linkedMapOf<String, AppActorQueuedAttributeMutation>()

        override fun load(appUserId: String): AppActorQueuedAttributeMutation? = mutations[appUserId]

        override fun save(
            appUserId: String,
            mutation: AppActorQueuedAttributeMutation?,
        ) {
            if (mutation == null || mutation.isEmpty()) {
                mutations.remove(appUserId)
            } else {
                mutations[appUserId] = mutation
            }
        }

        override fun pendingAppUserIds(): List<String> = mutations.keys.sorted()

        override fun loadDeliveredAttributionUserIds(): Set<String> = deliveredAttributionUserIds

        override fun saveDeliveredAttributionUserIds(userIds: Set<String>) {
            deliveredAttributionUserIds = userIds
        }

        override fun loadProfileContextFingerprint(appUserId: String): String? = fingerprints[appUserId]

        override fun saveProfileContextFingerprint(appUserId: String, fingerprint: String?) {
            if (fingerprint == null) fingerprints.remove(appUserId) else fingerprints[appUserId] = fingerprint
        }

        override var advertisingUsers: List<String> = emptyList()

        override fun clearAll() {
            advertisingUsers = emptyList()
            mutations.clear()
            fingerprints.clear()
            deliveredAttributionUserIds = emptySet()
        }

        private val fingerprints = linkedMapOf<String, String>()
        private var deliveredAttributionUserIds: Set<String> = emptySet()
    }

    private class FakeAttributesBackendClient(
        var failMutations: Boolean = false,
        var permanentMutationStatus: Int? = null,
        /** PATCHes carrying any of these keys fail with a 409, as a type conflict does. */
        var rejectedAttributeKeys: Set<String> = emptySet(),
        var deleteAttributeStatus: Int? = null,
        /** PATCHes for these users fail with the given status. */
        var failingUsers: Map<String, Int> = emptyMap(),
        var onAttributionPosted: suspend () -> Unit = {},
    ) : AppActorBackendClient {
        var mutationError: AppActorBackendException.Http? = null
        var identifierDeleteError: AppActorBackendException.Http? = null
        var beforeDelete: suspend () -> Unit = {}
        var patchAttempts = 0
        /** Each attribution post takes the next status here and fails with it, while any are left. */
        val attributionFailures = ArrayDeque<Int>()
        val patchRequests = mutableListOf<Pair<String, AppActorAttributesPatchRequestDTO>>()
        val deleteRequests = mutableListOf<Pair<String, String>>()
        val integrationRequests = mutableListOf<Pair<String, AppActorIntegrationIdentifierRequestDTO>>()
        val integrationDeleteRequests = mutableListOf<Pair<String, String>>()
        val attributionRequests = mutableListOf<Pair<String, AppActorAttributionRequestDTO>>()

        override suspend fun postUserAttributes(
            appUserId: String,
            request: AppActorAttributesPatchRequestDTO,
        ): AppActorBackendHttpResponse<Unit> = mutation {
            patchRequests += appUserId to request
        }

        override suspend fun patchUserAttributes(
            appUserId: String,
            request: AppActorAttributesPatchRequestDTO,
        ): AppActorBackendHttpResponse<Unit> {
            patchAttempts += 1
            failingUsers[appUserId]?.let { throw AppActorBackendException.Http(statusCode = it, signatureVerified = true) }
            if (request.attributes.keys.any { it in rejectedAttributeKeys }) {
                throw AppActorBackendException.Http(statusCode = 409, signatureVerified = true)
            }
            return mutation { patchRequests += appUserId to request }
        }

        override suspend fun deleteUserAttribute(
            appUserId: String,
            key: String,
        ): AppActorBackendHttpResponse<Unit> = mutation {
            deleteAttributeStatus?.let { throw AppActorBackendException.Http(statusCode = it, signatureVerified = true) }
            deleteRequests += appUserId to key
        }

        override suspend fun postIntegrationIdentifier(
            appUserId: String,
            request: AppActorIntegrationIdentifierRequestDTO,
        ): AppActorBackendHttpResponse<Unit> = mutation {
            integrationRequests += appUserId to request
        }

        override suspend fun deleteIntegrationIdentifier(
            appUserId: String,
            type: String,
        ): AppActorBackendHttpResponse<Unit> {
            beforeDelete()
            return mutation {
                identifierDeleteError?.let { throw it }
                integrationDeleteRequests += appUserId to type
            }
        }

        override suspend fun postAttribution(
            appUserId: String,
            request: AppActorAttributionRequestDTO,
        ): AppActorBackendHttpResponse<Unit> {
            attributionFailures.removeFirstOrNull()?.let { throw AppActorBackendException.Http(statusCode = it, signatureVerified = true) }
            return mutation { attributionRequests += appUserId to request }.also { onAttributionPosted() }
        }

        private fun mutation(block: () -> Unit): AppActorBackendHttpResponse<Unit> {
            if (failMutations) {
                throw AppActorBackendException.Network("offline")
            }
            mutationError?.let { throw it }
            permanentMutationStatus?.let { status ->
                throw AppActorBackendException.Http(statusCode = status, signatureVerified = true)
            }
            block()
            return AppActorBackendHttpResponse(body = Unit, statusCode = 204)
        }

        override suspend fun identify(request: AppActorIdentifyRequestDTO): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> =
            unused()

        override suspend fun login(
            request: AppActorLoginRequestDTO,
            stickyToken: String?,
        ): AppActorBackendHttpResponse<AppActorLoginResponseDTO> =
            unused()

        override suspend fun getOfferings(eTag: String?): AppActorBackendHttpResponse<AppActorOfferingsEnvelopeDTO> =
            unused()

        override suspend fun getCustomer(
            appUserId: String,
            eTag: String?,
        ): AppActorBackendHttpResponse<AppActorCustomerEnvelopeDTO> = unused()

        override suspend fun getRemoteConfigs(
            appUserId: String?,
            appVersion: String?,
            country: String?,
            eTag: String?,
        ): AppActorBackendHttpResponse<AppActorRemoteConfigsEnvelopeDTO> = unused()

        override suspend fun postExperimentAssignment(
            experimentKey: String,
            appUserId: String,
            appVersion: String?,
            country: String?,
            stickyToken: String?,
        ): AppActorBackendHttpResponse<AppActorExperimentAssignmentEnvelopeDTO> = unused()

        override suspend fun postGoogleReceipt(
            request: AppActorGoogleReceiptRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleReceiptResponseDTO> = unused()

        override suspend fun postGoogleRestore(
            request: AppActorGoogleRestoreRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleRestoreResponseDTO> = unused()

        override suspend fun postGoogleSync(
            request: AppActorGoogleSyncRequestDTO,
        ): AppActorBackendHttpResponse<AppActorGoogleSyncResponseDTO> = unused()

        private fun <T> unused(): AppActorBackendHttpResponse<T> {
            throw IllegalStateException("Unused in attributes manager tests.")
        }
    }
}
