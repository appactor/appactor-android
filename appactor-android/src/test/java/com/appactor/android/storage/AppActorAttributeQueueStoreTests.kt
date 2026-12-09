package com.appactor.android.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.backend.dto.AppActorAttributionRequestDTO
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppActorAttributeQueueStoreTests {

    private lateinit var context: Context
    private lateinit var store: AppActorSharedPrefsAttributeQueueStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = AppActorSharedPrefsAttributeQueueStore(context)
        store.clearAll()
    }

    @Test
    fun `pending mutations and profile fingerprints are trimmed at the max user limit`() {
        repeat(9) { index ->
            store.save(
                appUserId = "user_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("tier_$index")),
                ),
            )
        }

        assertNull(store.load("user_00"))
        (1..8).forEach { index ->
            assertNotNull(store.load("user_%02d".format(index)))
        }

        store.clearAll()

        repeat(9) { index ->
            store.saveProfileContextFingerprint(
                appUserId = "fp_%02d".format(index),
                fingerprint = "hash_$index",
            )
        }

        assertNull(store.loadProfileContextFingerprint("fp_00"))
        (1..8).forEach { index ->
            assertEquals("hash_$index", store.loadProfileContextFingerprint("fp_%02d".format(index)))
        }
    }

    @Test
    fun `trimming evicts fingerprint-only users before users with pending mutations`() {
        (1..7).forEach { index ->
            store.save(
                appUserId = "pending_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("gold_$index")),
                ),
            )
        }
        // Alphabetically after "pending_01", so eviction proves priority over lexicographic order.
        store.saveProfileContextFingerprint("zzz_fp_only", "fp_only_hash")

        store.save(
            appUserId = "new_user",
            mutation = AppActorQueuedAttributeMutation(
                attributes = mapOf("tier" to JsonPrimitive("platinum")),
            ),
        )

        assertNull(store.loadProfileContextFingerprint("zzz_fp_only"))
        (1..7).forEach { index ->
            assertNotNull(store.load("pending_%02d".format(index)))
        }
        assertNotNull(store.load("new_user"))
    }

    @Test
    fun `orphaned attribution snapshots do not count toward user limit or evict pending users`() {
        val prefs = context.getSharedPreferences("appactor_attribute_queue", Context.MODE_PRIVATE)
        prefs.edit().apply {
            (1..5).forEach { index ->
                putString("attribution_snapshot:legacy_%02d".format(index), """{"provider":"custom"}""")
            }
        }.commit()

        (1..8).forEach { index ->
            store.save(
                appUserId = "user_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("tier_$index")),
                ),
            )
        }

        (1..8).forEach { index ->
            assertNotNull(store.load("user_%02d".format(index)))
        }
        assertEquals((1..8).map { "user_%02d".format(it) }, store.pendingAppUserIds())
    }

    @Test
    fun `delivered attribution users key does not count toward user limit or evict pending users`() {
        store.saveDeliveredAttributionUserIds(setOf("anon_1", "anon_2", "anon_3"))
        assertEquals(setOf("anon_1", "anon_2", "anon_3"), store.loadDeliveredAttributionUserIds())

        (1..8).forEach { index ->
            store.save(
                appUserId = "user_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attribution = AppActorAttributionRequestDTO(provider = "custom", campaign = "camp_$index"),
                ),
            )
        }

        assertEquals((1..8).map { "user_%02d".format(it) }, store.pendingAppUserIds())
        assertEquals(setOf("anon_1", "anon_2", "anon_3"), store.loadDeliveredAttributionUserIds())

        // Clearing delivered users removes the SharedPreferences entry cleanly.
        store.saveDeliveredAttributionUserIds(emptySet())
        val prefs = context.getSharedPreferences("appactor_attribute_queue", Context.MODE_PRIVATE)
        assertTrue(store.loadDeliveredAttributionUserIds().isEmpty())
        assertEquals(false, prefs.contains("delivered_attribution_users"))
    }

    @Test
    fun `trimming prunes delivered attribution users when the last queued attribution is evicted`() {
        store.save(
            appUserId = "user_00",
            mutation = AppActorQueuedAttributeMutation(
                attribution = AppActorAttributionRequestDTO(provider = "custom", campaign = "winter"),
            ),
        )
        store.saveDeliveredAttributionUserIds(setOf("anon_a"))

        (1..8).forEach { index ->
            store.save(
                appUserId = "user_%02d".format(index),
                mutation = AppActorQueuedAttributeMutation(
                    attributes = mapOf("tier" to JsonPrimitive("tier_$index")),
                ),
            )
        }

        assertNull(store.load("user_00"))
        assertTrue(store.loadDeliveredAttributionUserIds().isEmpty())
    }
}
