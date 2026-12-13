package com.appactor.android.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class PlayDeviceIdentifiersTests {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `reflective calls reach both optional APIs`() {
        val play = PlayDeviceIdentifiers(context) { name ->
            when (name) {
                "com.google.android.gms.ads.identifier.AdvertisingIdClient",
                "com.google.android.gms.appset.AppSet",
                "com.google.android.gms.tasks.Tasks" -> Stub::class.java
                "com.google.android.gms.appset.AppSetIdClient" -> Client::class.java
                "com.google.android.gms.appset.AppSetIdInfo" -> AppSetInfo::class.java
                "com.google.android.gms.tasks.Task" -> Task::class.java
                else -> throw ClassNotFoundException(name)
            }
        }
        assertEquals("12345678-1234-1234-1234-123456789abc", play.advertisingId())
        assertEquals("app-set", play.appSetId())
    }

    @Test
    fun `reflection preserves an interrupted lookup`() {
        val play = PlayDeviceIdentifiers(context) { InterruptedClient::class.java }
        try {
            assertThrows(InterruptedException::class.java) { play.advertisingId() }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `reflection propagates virtual machine errors`() {
        val play = PlayDeviceIdentifiers(context) { FatalClient::class.java }
        assertThrows(OutOfMemoryError::class.java) { play.advertisingId() }
    }

    @Test
    fun `limited tracking does not call the identifier getter`() {
        val play = PlayDeviceIdentifiers(context) { LimitedClient::class.java }
        LimitedClient.reads = 0
        assertNull(play.advertisingId())
        assertEquals(0, LimitedClient.reads)
    }

    class Task
    class Client { fun getAppSetIdInfo() = Task() }
    class AppSetInfo { fun getId() = "app-set" }

    @Suppress("UNUSED_PARAMETER")
    object Stub {
        @JvmStatic fun getClient(context: Context) = Client()
        @JvmStatic fun await(task: Task, timeout: Long, unit: TimeUnit) = AppSetInfo()
        @JvmStatic fun getAdvertisingIdInfo(context: Context) = this
        fun isLimitAdTrackingEnabled() = false
        fun getId() = "12345678-1234-1234-1234-123456789abc"
    }

    @Suppress("UNUSED_PARAMETER")
    object InterruptedClient {
        @JvmStatic fun getAdvertisingIdInfo(context: Context): Nothing = throw InterruptedException()
    }

    @Suppress("UNUSED_PARAMETER")
    object FatalClient {
        @JvmStatic fun getAdvertisingIdInfo(context: Context): Nothing = throw OutOfMemoryError("synthetic")
    }

    @Suppress("UNUSED_PARAMETER")
    object LimitedClient {
        var reads = 0
        @JvmStatic fun getAdvertisingIdInfo(context: Context) = this
        fun isLimitAdTrackingEnabled() = true
        fun getId(): String { reads++; return "unavailable" }
    }
}
