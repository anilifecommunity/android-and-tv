package com.anilili.data.extensions

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal class NativeSettingsUnavailable : IllegalStateException("Native source settings are no longer available")

private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.let {
    require(!it.isString); requireNotNull(it.booleanOrNull)
}

/** Private bounded transport only. Binder and the owning UI lifecycle supply its authority. */
internal interface NativeSettingsRpc : Closeable {
    fun request(value: JsonObject): JsonObject
}

/** The registry transaction spans the edit; a code update cannot race a pre-write proof check. */
internal class NativeSettingsCheckedRpc(private val packages: NativePackageStore, private val installed: NativeInstalledPackage,
    private val endpoint: NativeSettingsPreferencesEndpoint) : NativeSettingsRpc {
    init { require(endpoint.identity == (installed.profileId to installed.source.packageKey)) }
    override fun request(value: JsonObject): JsonObject {
        try { return runBlocking(Dispatchers.IO) { packages.withSettings(installed) { endpoint.request(value) } } }
        catch (_: Exception) { throw NativeSettingsUnavailable() }
    }
    override fun close() = endpoint.close()
    override fun toString() = "NativeSettingsCheckedRpc"
}

/** Main-process endpoint delegates every read/edit to the existing encrypted profile/package owner. */
internal class NativeSettingsPreferencesEndpoint(private val context: NativeSourcePreferences.NativePreferenceContext,
    private val verify: () -> Unit) : NativeSettingsRpc {
    internal val identity = context.storageIdentity()
    init { context.requireUserSettings() }
    private val closed = AtomicBoolean(false)
    @Synchronized override fun request(value: JsonObject): JsonObject {
        try {
            check(!closed.get()); verify(); context.requireCurrent()
            require(extensionCanonical(value).size <= 256 * 1024)
            val op = value.getValue("op").extensionString(16)
            if (op == "current") {
                value.fields("op")
                return buildJsonObject { put("current", true); put("cookieSession", context.cookieSession) }
            }
            val name = NativePreferenceValues.name(value.getValue("name").extensionString(512))
            val runtime = value.flag("runtime")
            val prefs = if (runtime) context.runtimePreferences(name) else context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val before = prefs.all.mapValues { NativePreferenceValues.encode(requireNotNull(it.value)) }
            if (op == "all") {
                value.fields("op", "name", "runtime")
                val result = buildJsonObject { put("values", JsonObject(before)) }
                require(extensionCanonical(result).size <= 256 * 1024)
                verify(); context.requireCurrent()
                return result
            }
            require(op == "edit"); value.fields("op", "name", "runtime", "clear", "changes")
            val clear = value.flag("clear")
            val changes = value.getValue("changes").extensionObject().also { require(it.size <= 4096) }
                .mapKeys { NativePreferenceValues.name(it.key) }
            // Validate every type and the bounded response before changing durable preferences.
            val decoded = changes.mapValues { if (it.value == JsonNull) null else NativePreferenceValues.decode(it.value) }
            val after = (if (clear) emptyMap() else before).toMutableMap()
            decoded.forEach { (key, item) -> if (item == null) after.remove(key) else after[key] = NativePreferenceValues.encode(item) }
            val changed = (before.keys + after.keys).filter { before[it] != after[it] }
            val reply = buildJsonObject { put("saved", true); put("changed", JsonArray(changed.map(::JsonPrimitive))) }
            require(extensionCanonical(reply).size <= 256 * 1024)
            val editor = prefs.edit()
            if (clear) editor.clear()
            decoded.forEach { (key, item) -> when (item) {
                null -> editor.remove(key)
                is String -> editor.putString(key, item)
                is Int -> editor.putInt(key, item)
                is Long -> editor.putLong(key, item)
                is Float -> editor.putFloat(key, item)
                is Boolean -> editor.putBoolean(key, item)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") editor.putStringSet(key, (item as Set<String>).toMutableSet()) }
                else -> error("Unknown native setting")
            } }
            verify(); context.requireCurrent()
            if (!editor.commit()) return buildJsonObject { put("saved", false); put("changed", JsonArray(emptyList())) }
            // The existing owner advances its own USER_SETTINGS revision, retaining this lease.
            check(!closed.get()); verify(); context.requireCurrent()
            return reply
        } catch (_: Exception) { throw NativeSettingsUnavailable() }
    }
    override fun close() { if (closed.compareAndSet(false, true)) context.close() }
    override fun toString() = "NativeSettingsPreferencesEndpoint"
}

/** A remote view, never a store. No token/profile/configuration snapshot is cached in the UI process. */
internal class NativeSettingsPrivateContext(base: Context, private val rpc: NativeSettingsRpc) : ContextWrapper(base), NativePrivateAccess, Closeable {
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val resources = mutableSetOf<Closeable>()
    private val preferences = mutableMapOf<Pair<String, Boolean>, RemotePreferences>()
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        require(mode == Context.MODE_PRIVATE)
        return preferences(requireNotNull(name), false)
    }
    override fun runtimePreferences(name: String) = preferences(name, true)
    private fun preferences(name: String, runtime: Boolean): SharedPreferences {
        val key = NativePreferenceValues.name(name) to runtime
        requireCurrent()
        return synchronized(lock) {
            check(!closed.get()); require(key in preferences || preferences.size < 256)
            preferences.getOrPut(key) { RemotePreferences(key.first, runtime) }
        }
    }
    private fun call(value: JsonObject): JsonObject {
        try {
            check(!closed.get()); require(extensionCanonical(value).size <= 256 * 1024)
            return rpc.request(value).also { check(!closed.get()); require(extensionCanonical(it).size <= 256 * 1024) }
        } catch (_: Exception) { throw NativeSettingsUnavailable() }
    }
    private fun currentReply(): JsonObject {
        val reply = call(buildJsonObject { put("op", "current") })
        reply.fields("current", "cookieSession"); check(reply.flag("current"))
        val session = reply.getValue("cookieSession").extensionString(36)
        require(UUID.fromString(session).toString() == session)
        return reply
    }
    override val cookieSession: String get() = currentReply().getValue("cookieSession").extensionString(36)
    override fun requireCurrent() { currentReply() }
    override fun onClose(resource: Closeable) {
        try { requireCurrent(); synchronized(lock) { check(!closed.get()); require(resources.size < 32); resources += resource } }
        catch (failure: Throwable) { try { resource.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }; throw failure }
    }
    override fun release(resource: Closeable) { synchronized(lock) { resources.remove(resource) } }
    /** Main owner already revoked it. Do not synchronously call back into the closing Binder. */
    fun retire() = closeLocal(false)
    override fun close() = closeLocal(true)
    private fun closeLocal(notifyOwner: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        val active = synchronized(lock) {
            preferences.values.forEach { it.listeners.clear() }; preferences.clear()
            resources.toList().also { resources.clear() }
        }
        try { active.forEach { try { it.close() } catch (_: Exception) { } } }
        finally { if (notifyOwner) try { rpc.close() } catch (_: Exception) { } }
    }
    private inner class RemotePreferences(private val name: String, private val runtime: Boolean) : SharedPreferences {
        val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        private fun request(op: String, extra: JsonObject = JsonObject(emptyMap())) = call(buildJsonObject {
            put("op", op); put("name", name); put("runtime", runtime); extra.forEach { (key, value) -> put(key, value) }
        })
        override fun getAll(): MutableMap<String, *> {
            val reply = request("all"); reply.fields("values")
            return reply.getValue("values").extensionObject().also { require(it.size <= 4096) }
                .mapKeys { NativePreferenceValues.name(it.key) }.mapValues { NativePreferenceValues.decode(it.value) }.toMutableMap()
        }
        private inline fun <reified T> value(key: String?, fallback: T): T {
            val checked = NativePreferenceValues.name(requireNotNull(key))
            val values = getAll()
            if (checked !in values) return fallback
            return values[checked] as? T ?: throw ClassCastException("Native setting has a different type")
        }
        override fun getString(key: String?, defValue: String?) = value(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            val checked = NativePreferenceValues.name(requireNotNull(key)); val values = getAll()
            if (checked !in values) return defValues?.toMutableSet()
            @Suppress("UNCHECKED_CAST")
            return (values[checked] as? Set<String>)?.toMutableSet() ?: throw ClassCastException("Native setting has a different type")
        }
        override fun getInt(key: String?, defValue: Int) = value(key, defValue)
        override fun getLong(key: String?, defValue: Long) = value(key, defValue)
        override fun getFloat(key: String?, defValue: Float) = value(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean) = value(key, defValue)
        override fun contains(key: String?) = NativePreferenceValues.name(requireNotNull(key)) in getAll()
        override fun edit(): SharedPreferences.Editor { requireCurrent(); return Editor() }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            requireCurrent(); synchronized(lock) { require(listeners.size < 128); listeners += requireNotNull(listener) }
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) { synchronized(lock) { listeners.remove(listener) } }
        private inner class Editor : SharedPreferences.Editor {
            private var clear = false
            private val changes = linkedMapOf<String, JsonElement>()
            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                val checked = NativePreferenceValues.name(requireNotNull(key)); require(checked in changes || changes.size < 4096)
                changes[checked] = value?.let(NativePreferenceValues::encode) ?: JsonNull
                return this
            }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = put(key, null)
            override fun clear(): SharedPreferences.Editor { clear = true; return this }
            override fun apply() { if (!commit()) throw IOException("Native private settings could not be saved") }
            override fun commit(): Boolean {
                val reply = request("edit", buildJsonObject { put("clear", clear); put("changes", JsonObject(changes.toMap())) })
                reply.fields("saved", "changed")
                val saved = reply.flag("saved")
                val changed = reply.getValue("changed").extensionArray(8192).map { NativePreferenceValues.name(it.extensionString(512)) }
                if (saved && changed.isNotEmpty()) {
                    val recipients = synchronized(lock) { listeners.toList() }
                    val notify = Runnable {
                        if (runCatching { requireCurrent() }.isSuccess) for (listener in recipients) for (key in changed) {
                            if (!closed.get() && synchronized(lock) { listener in listeners }) listener.onSharedPreferenceChanged(this@RemotePreferences, key)
                        }
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else Handler(Looper.getMainLooper()).post(notify)
                }
                return saved
            }
        }
    }
    override fun toString() = "NativeSettingsPrivateContext"
}
