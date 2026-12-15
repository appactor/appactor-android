package com.appactor.android.storage

import android.content.Context
import android.util.AtomicFile
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorError
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Device-local replacement for the string, set and timestamp stores previously in shared_prefs. */
internal class AppActorDevicePreferences private constructor(private val file: AtomicFile) {
    private var entries: Map<String, JsonElement> = try {
        Json.parseToJsonElement(file.readFully().decodeToString()).jsonObject.also { data ->
            // Validate the whole file now so a bad shape cannot fail later in all/getStringSet.
            require(data.values.all { value ->
                when (value) {
                    is JsonArray -> value.all { it is JsonPrimitive && it.isString }
                    is JsonPrimitive -> value.isString || value.longOrNull != null
                    else -> false
                }
            })
        }
    } catch (_: IllegalArgumentException) {
        // Keep the bytes for recovery. Never treat an I/O failure as malformed JSON.
        val source = file.baseFile
        val moved = source.renameTo(File(source.parentFile, source.name + ".corrupt"))
        AppActorLogger.warn("Malformed device preferences. Quarantined: $moved")
        emptyMap()
    } catch (missing: java.io.FileNotFoundException) {
        if (file.baseFile.exists()) throw missing
        emptyMap()
    }

    val all: Map<String, Any> get() = synchronized(this) {
        entries.mapValues { (_, value) ->
            when (value) {
                is JsonArray -> value.map { it.jsonPrimitive.content }.toSet()
                is JsonPrimitive -> if (value.isString) value.content else value.longOrNull ?: value.content
                else -> error("Unexpected AppActor preference type")
            }
        }
    }

    fun contains(key: String) = synchronized(this) { key in entries }
    fun getString(key: String, fallback: String?): String? = synchronized(this) {
        (entries[key] as? JsonPrimitive)?.content ?: fallback
    }

    fun getStringSet(key: String, fallback: Set<String>?): Set<String>? = synchronized(this) {
        (entries[key] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet() ?: fallback
    }

    fun edit() = Editor()

    inner class Editor {
        private val changes = mutableMapOf<String, JsonElement?>()
        private var clearFirst = false

        fun clear() = apply { clearFirst = true }
        fun remove(key: String) = apply { changes[key] = null }
        fun putString(key: String, value: String?) = apply { changes[key] = value?.let(::JsonPrimitive) }
        fun putStringSet(key: String, value: Set<String>) = apply { changes[key] = JsonArray(value.map(::JsonPrimitive)) }
        fun putLong(key: String, value: Long) = apply { changes[key] = JsonPrimitive(value) }

        fun apply(verify: Boolean = false) = synchronized(this@AppActorDevicePreferences) {
            val next = if (clearFirst) mutableMapOf() else entries.toMutableMap()
            for ((key, value) in changes) {
                if (value == null) next.remove(key) else next[key] = value
            }
            if (next != entries) {
                try {
                    if (next.isEmpty()) {
                        // Reset must still work when there is no room for a replacement file.
                        file.delete()
                        if (file.baseFile.exists()) throw IOException("Device preference deletion failed")
                    } else {
                        file.writeAtomically(JsonObject(next).toString().encodeToByteArray(), verify)
                    }
                } catch (error: IOException) {
                    // A failed identity switch or consent write must not look successful.
                    AppActorLogger.warn("Could not save AppActor device preferences.")
                    throw AppActorError.Unknown("Could not save AppActor device preferences.", error)
                }
                entries = next
            }
        }
    }

    companion object {
        private val instances = mutableMapOf<File, WeakReference<AppActorDevicePreferences>>()

        fun location(directory: File, name: String) = File(directory, "preferences/$name.json")

        @Synchronized
        fun open(context: Context, directory: File, name: String, sanitize: (String, String) -> String?): AppActorDevicePreferences {
            val path = location(directory, name)
            instances[path]?.get()?.let { if (path.exists() || it.entries.isEmpty()) return it }
            val prefs = AppActorDevicePreferences(AtomicFile(path))
            // Only the legacy root can claim unscoped preferences. Attribute queues
            // already include the API-key hash, so migrate each under its own key.
            if (directory == AppActorProjectStorage.root(context) || name.startsWith("appactor_attribute_queue_")) {
                val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                val old = legacy.all
                if (old.isNotEmpty()) {
                    if (!path.exists()) {
                        val editor = prefs.edit()
                        for ((key, value) in old) {
                            when (value) {
                                is String -> editor.putString(key, sanitize(key, value))
                                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                                is Number -> editor.putLong(key, value.toLong())
                                else -> editor.putString(key, value.toString())
                            }
                        }
                        editor.apply(verify = true)
                    }
                    legacy.edit().clear().commit()
                }
            }
            instances.entries.removeAll { it.value.get() == null }
            instances[path] = WeakReference(prefs)
            return prefs
        }
    }
}

internal fun Context.appActorPreferences(
    name: String,
    directory: File = AppActorProjectStorage.root(this),
    sanitize: (String, String) -> String? = { _, value -> value },
) = AppActorDevicePreferences.open(applicationContext, directory, name, sanitize)
