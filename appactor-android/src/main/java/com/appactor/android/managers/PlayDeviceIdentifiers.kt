package com.appactor.android.managers

import android.content.Context
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Optional Play Services APIs. Only invoked on the IO dispatcher after explicit opt-in. */
internal class PlayDeviceIdentifiers(
    private val context: Context,
    private val resolve: (String) -> Class<*> = { Class.forName(it) },
) {
    fun advertisingId(): String? = optional {
        val client = resolve("com.google.android.gms.ads.identifier.AdvertisingIdClient")
        val info = client.getMethod("getAdvertisingIdInfo", Context::class.java).invoke(null, context)
            ?: return@optional null
        val limited = info.javaClass.getMethod("isLimitAdTrackingEnabled").invoke(info) as? Boolean
            ?: return@optional null
        advertisingId(limited) { info.javaClass.getMethod("getId").invoke(info) as? String }
    }

    fun appSetId(): String? = optional {
        val appSet = resolve("com.google.android.gms.appset.AppSet")
        val client = appSet.getMethod("getClient", Context::class.java).invoke(null, context) ?: return@optional null
        val task = resolve("com.google.android.gms.appset.AppSetIdClient")
            .getMethod("getAppSetIdInfo").invoke(client)
        val info = resolve("com.google.android.gms.tasks.Tasks").getMethod(
            "await", resolve("com.google.android.gms.tasks.Task"), Long::class.javaPrimitiveType, TimeUnit::class.java,
        ).invoke(null, task, 2L, TimeUnit.SECONDS) ?: return@optional null
        val id = resolve("com.google.android.gms.appset.AppSetIdInfo").getMethod("getId").invoke(info) as? String
        id?.takeIf { it.matches(Regex("[a-zA-Z0-9._-]{1,255}")) && it != ZERO_UUID }
    }

    // The host can include either library independently. Missing or incompatible services
    // must not prevent collection of the other identifier or the existing install ID.
    private inline fun optional(read: () -> String?): String? = try {
        read()
    } catch (error: InvocationTargetException) {
        when (val cause = error.cause) {
            is InterruptedException -> {
                Thread.currentThread().interrupt()
                throw cause
            }
            is CancellationException -> throw cause
            is VirtualMachineError -> throw cause
            else -> null
        }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }

    companion object {
        private const val ZERO_UUID = "00000000-0000-0000-0000-000000000000"

        private val uuidPattern = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        internal fun advertisingId(limited: Boolean, read: () -> String?): String? {
            if (limited) return null
            val value = read() ?: return null
            return value.takeIf { it != ZERO_UUID && uuidPattern.matches(it) }
        }
    }
}
