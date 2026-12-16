package com.anilili.data.extensions

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.storage.validateLocalId
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

internal enum class NativePreferencePurpose { RUNTIME_CACHE, USER_SETTINGS }
internal class NativePreferenceStamp(val profileId: String, val packageKey: String, val configurationRevision: Long) {
    override fun toString() = "NativePreferenceStamp"
}
internal data class NativeBindingProof(val revision: Long, val codeSha256: String?) {
    init { require(revision in 0..MAX_EXTENSION_INTEGER && (if (revision == 0L) codeSha256 == null else codeSha256?.matches(EXTENSION_HASH) == true)) }
    override fun toString() = "NativeBindingProof"
}

/** SDK preferences reuse the profile's encrypted auth file and its existing swap/removal journal. */
internal class NativeSourcePreferences(private val application: Context, private val activeProfile: () -> String) {
    private val lock get() = STORE_LOCK
    private val leases = mutableSetOf<NativePreferenceContext>()
    private var paused = false
    private val commits = mutableMapOf<Pair<String, String>, NativePrivateCommit>()
    private val _configurationChanges = MutableStateFlow(0L)
    val configurationChanges = _configurationChanges.asStateFlow()

    fun open(profile: String, packageKey: String, purpose: NativePreferencePurpose = NativePreferencePurpose.RUNTIME_CACHE): NativePreferenceContext =
        openInternal(profile, packageKey, purpose, false)
    fun openStaged(profile: String, packageKey: String): NativePreferenceContext = openInternal(profile, packageKey, NativePreferencePurpose.RUNTIME_CACHE, true)
    private fun openInternal(profile: String, packageKey: String, purpose: NativePreferencePurpose, staged: Boolean): NativePreferenceContext = synchronized(lock) {
        validateLocalId(profile); require(EXTENSION_HASH.matches(packageKey))
        check(!paused && profile == activeProfile()) { "Native settings profile is no longer current" }
        require(leases.size < 16) { "Native private settings lease limit" }
        noJournal(profile, packageKey)
        val root = read(profile, packageKey)
        val revision = root.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER)
        NativePreferenceContext(profile, packageKey, purpose, revision, if (staged) root else null).also { leases += it }
    }

    /** Revoke callbacks before profile files can move. Never acquire Profiles' lifecycle mutex. */
    fun pause() {
        val active = synchronized(lock) { paused = true; leases.toList() }
        var failure: Throwable? = null
        active.forEach { try { it.close() } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) } }
        failure?.let { throw it }
    }
    fun resume() = synchronized(lock) { paused = false }

    fun configuration(profile: String, packageKey: String): Long = synchronized(lock) {
        check(!paused && profile == activeProfile()) { "Native settings profile changed" }
        noJournal(profile, packageKey)
        read(profile, packageKey).getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER)
    }
    internal fun owns(context: NativePreferenceContext): Boolean = context.owner() === this
    internal fun requireActiveProfile(profile: String) = synchronized(lock) {
        check(!paused && profile == activeProfile()) { "Native source profile is no longer current" }
    }

    private fun store(profile: String, packageKey: String): SecureTokenStore {
        validateLocalId(profile); require(EXTENSION_HASH.matches(packageKey))
        val binding = extensionCanonical(JsonArray(listOf(profile, packageKey).map(::JsonPrimitive)))
        return SecureTokenStore(application, "native_source_prefs_v1_${extensionSha256(binding)}")
    }
    private fun journalStore(profile: String, packageKey: String): SecureTokenStore {
        validateLocalId(profile); require(EXTENSION_HASH.matches(packageKey))
        val binding = extensionCanonical(JsonArray(listOf(profile, packageKey).map(::JsonPrimitive)))
        return SecureTokenStore(application, "native_source_stage_v1_${extensionSha256(binding)}")
    }
    private fun noJournal(profile: String, packageKey: String) {
        check(!journalStore(profile, packageKey).isPresent()) { "Native source settings require interrupted-update recovery" }
    }

    private fun read(profile: String, packageKey: String): JsonObject {
        val text = store(profile, packageKey).loadStrict() ?: return buildJsonObject {
            put("schema", 1); put("configurationRevision", 0); put("names", JsonObject(emptyMap()))
        }
        return validateRoot(extensionJson(text.toByteArray(Charsets.UTF_8), MAX_BYTES))
    }
    private fun validateRoot(root: JsonObject): JsonObject = root.also {
            root.fields("schema", "configurationRevision", "names")
            root.getValue("schema").extensionInteger(1, 1)
            root.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER)
            val names = root.getValue("names").extensionObject(); require(names.size <= 256)
            var keys = 0
            names.forEach { (name, raw) ->
                checkedName(name); val values = raw.extensionObject(); keys += values.size
                require(keys <= 4096); values.forEach { (name, value) -> checkedName(name); decode(value) }
            }
    }

    internal fun prepareCommit(context: NativePreferenceContext, before: NativeBindingProof, after: NativeBindingProof): NativePrivateCommit {
        require(owns(context))
        val token = context.preparePrivateCommit(before, after)
        try {
            val others = synchronized(lock) { leases.filter { it !== context && it.storageIdentity() == context.storageIdentity() } }
            others.forEach { it.close() }
            synchronized(lock) {
                context.requireCurrent()
                val bytes = extensionCanonical(token.payload); require(bytes.size <= JOURNAL_BYTES)
                journalStore(token.profile, token.packageKey).save(bytes.toString(Charsets.UTF_8))
            }
            return token
        } catch (failure: Throwable) {
            synchronized(lock) { commits.remove(token.profile to token.packageKey, token) }
            throw failure
        }
    }

    internal inner class NativePrivateCommit internal constructor(internal val context: NativePreferenceContext,
        before: NativeBindingProof, after: NativeBindingProof, base: JsonObject, target: JsonObject) {
        private val stamp = context.stamp()
        internal val profile = stamp.profileId
        internal val packageKey = stamp.packageKey
        internal val payload = buildJsonObject {
            put("profile", profile); put("package", packageKey)
            put("beforeRevision", before.revision); put("beforeCode", before.codeSha256?.let(::JsonPrimitive) ?: JsonNull)
            put("afterRevision", after.revision); put("afterCode", after.codeSha256?.let(::JsonPrimitive) ?: JsonNull)
            put("before", base); put("after", target)
        }
        internal fun apply() = synchronized(lock) {
            check(commits[profile to packageKey] === this); context.requireCurrent()
            val stored = requireNotNull(journalStore(profile, packageKey).loadStrict())
            require(extensionJson(stored.toByteArray(Charsets.UTF_8), JOURNAL_BYTES) == payload)
            val actual = read(profile, packageKey)
            check(actual == payload["before"]) { "Working source settings changed before commit" }
            if (actual != payload["after"]) store(profile, packageKey).save(requireNotNull(payload["after"]).toString())
        }
        internal fun settle(proof: NativeBindingProof) = synchronized(lock) {
            try { recover(profile, packageKey, proof, payload); context.allowCommitRetry() }
            finally { commits.remove(profile to packageKey, this) }
        }
        override fun toString() = "NativePrivateCommit"
    }

    internal fun recover(profile: String, packageKey: String, proof: NativeBindingProof): Boolean = synchronized(lock) {
        requireActiveProfile(profile)
        check(commits[profile to packageKey] == null) { "Native source update is still running" }
        recover(profile, packageKey, proof, null)
    }
    private fun recover(profile: String, packageKey: String, proof: NativeBindingProof, expected: JsonObject?): Boolean {
        // Managed cancellation cleanup may run while paused, before Profiles moves the auth file.
        check(profile == activeProfile()) { "Native settings recovery belongs to another profile" }
        val journal = journalStore(profile, packageKey)
        val text = journal.loadStrict() ?: return false
        val root = extensionJson(text.toByteArray(Charsets.UTF_8), JOURNAL_BYTES)
        root.fields("profile", "package", "beforeRevision", "beforeCode", "afterRevision", "afterCode", "before", "after")
        require(root["profile"]?.extensionString(128) == profile && root["package"]?.extensionString(64, EXTENSION_HASH) == packageKey
            && (expected == null || expected == root)) { "Native recovery journal changed" }
        fun recordedProof(prefix: String) = NativeBindingProof(root.getValue("${prefix}Revision").extensionInteger(0, MAX_EXTENSION_INTEGER),
            root.sourceText("${prefix}Code", 64)?.also { require(EXTENSION_HASH.matches(it)) })
        val before = validateRoot(root.getValue("before").extensionObject())
        val after = validateRoot(root.getValue("after").extensionObject())
        require(before["configurationRevision"] == after["configurationRevision"])
        val target = when (proof) { recordedProof("before") -> before; recordedProof("after") -> after; else -> error("Native recovery needs its original database receipt") }
        val actual = read(profile, packageKey)
        check(actual == before || actual == after) { "Unknown source settings preserved for recovery" }
        if (actual != target) store(profile, packageKey).save(target.toString())
        journal.clear()
        return true
    }

    inner class NativePreferenceContext internal constructor(private val profile: String, private val packageKey: String,
        private val purpose: NativePreferencePurpose, private var configuration: Long, private var stagedBase: JsonObject? = null) : ContextWrapper(application), Closeable, NativePrivateAccess {
        private var stagedRoot = stagedBase
        private var frozen = false
        private var closed = false
        private val resources = mutableSetOf<Closeable>()
        private val preferences = mutableMapOf<Pair<String, NativePreferencePurpose>, PrivatePreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = synchronized(lock) {
            require(mode == Context.MODE_PRIVATE); preference(requireNotNull(name), purpose)
        }
        override fun runtimePreferences(name: String): SharedPreferences = synchronized(lock) { preference(name, NativePreferencePurpose.RUNTIME_CACHE) }
        override fun requireCurrent() = synchronized(lock) { root(); Unit }
        internal fun owner(): NativeSourcePreferences = this@NativeSourcePreferences
        internal fun storageIdentity(): Pair<String, String> = profile to packageKey
        internal fun preparePrivateCommit(before: NativeBindingProof, after: NativeBindingProof): NativePrivateCommit = synchronized(lock) {
            current()
            val base = requireNotNull(stagedBase) { "Native discovery needs staged private settings" }
            val target = requireNotNull(stagedRoot)
            check(!frozen); noJournal(profile, packageKey)
            check(read(profile, packageKey) == base) { "Working source settings changed during discovery" }
            require(after.revision == before.revision + 1 && after.codeSha256 != null)
            NativePrivateCommit(this, before, after, base, target).also { commits[profile to packageKey] = it; frozen = true }
        }
        internal fun stamp(): NativePreferenceStamp = synchronized(lock) { root(); NativePreferenceStamp(profile, packageKey, configuration) }
        internal fun requireStamp(expected: NativePreferenceStamp) = synchronized(lock) {
            check(expected.profileId == profile && expected.packageKey == packageKey && expected.configurationRevision == configuration) { "Native private binding changed" }
            root(); Unit
        }
        internal fun isStaged(): Boolean = stagedBase != null
        internal fun requireUserSettings() = synchronized(lock) {
            root(); check(purpose == NativePreferencePurpose.USER_SETTINGS && !isStaged()) { "Native UI needs a user settings lease" }
        }
        internal fun allowCommitRetry() = synchronized(lock) { if (!closed) frozen = false }
        internal fun rebaseStagedBeforeExecution() = synchronized(lock) {
            current(); check(!frozen && stagedBase != null && stagedRoot == stagedBase)
            noJournal(profile, packageKey)
            val current = read(profile, packageKey)
            check(current.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER) == configuration)
            stagedBase = current; stagedRoot = current
        }
        override fun onClose(resource: Closeable) {
            try { synchronized(lock) { root(); require(resources.size < 32); resources += resource } }
            catch (failure: Throwable) { try { resource.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }; throw failure }
        }
        override fun release(resource: Closeable) = synchronized(lock) { resources.remove(resource); Unit }
        private fun preference(name: String, writePurpose: NativePreferencePurpose): SharedPreferences {
            current(); val checked = checkedName(name); val identity = checked to writePurpose
            require(identity in preferences || preferences.size < 256)
            return preferences.getOrPut(identity) { PrivatePreferences(checked, writePurpose) }
        }
        override fun close() {
            val active = synchronized(lock) {
                closed = true; preferences.values.forEach { it.listeners.clear() }; leases.remove(this)
                stagedBase = null; stagedRoot = null
                resources.toList().also { resources.clear() }
            }
            var failure: Throwable? = null
            active.forEach { try { it.close() } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) } }
            failure?.let { throw it }
        }
        private fun current() {
            check(this in leases && !closed && !paused && profile == activeProfile()) { "Native settings lease was retired" }
            val committing = commits[profile to packageKey]
            check(committing == null || committing.context === this) { "Native source settings are being committed" }
            if (committing == null) noJournal(profile, packageKey)
        }
        private fun root(): JsonObject {
            current()
            val current = read(profile, packageKey)
            check(current.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER) == configuration) { "Native settings configuration changed" }
            return (stagedRoot ?: current).also {
                check(it.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER) == configuration) { "Native settings configuration changed" }
            }
        }
        private fun values(name: String): JsonObject = root().getValue("names").extensionObject()[name]?.extensionObject() ?: JsonObject(emptyMap())

        private inner class PrivatePreferences(private val name: String, private val writePurpose: NativePreferencePurpose) : SharedPreferences {
            val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
            override fun getAll(): MutableMap<String, *> = synchronized(lock) { values(name).mapValues { decode(it.value) }.toMutableMap() }
            private inline fun <reified T> value(key: String?, fallback: T): T = synchronized(lock) {
                val raw = values(name)[checkedName(requireNotNull(key))] ?: return@synchronized fallback
                val decoded = decode(raw)
                if (decoded is T) decoded else throw ClassCastException("Native setting has a different type")
            }
            override fun getString(key: String?, defValue: String?): String? = value(key, defValue)
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(lock) {
                val raw = values(name)[checkedName(requireNotNull(key))] ?: return@synchronized defValues?.toMutableSet()
                @Suppress("UNCHECKED_CAST")
                (decode(raw) as? Set<String>)?.toMutableSet() ?: throw ClassCastException("Native setting has a different type")
            }
            override fun getInt(key: String?, defValue: Int) = value(key, defValue)
            override fun getLong(key: String?, defValue: Long) = value(key, defValue)
            override fun getFloat(key: String?, defValue: Float) = value(key, defValue)
            override fun getBoolean(key: String?, defValue: Boolean) = value(key, defValue)
            override fun contains(key: String?): Boolean = synchronized(lock) { checkedName(requireNotNull(key)) in values(name) }
            override fun edit(): SharedPreferences.Editor = synchronized(lock) { current(); PrivateEditor() }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = synchronized(lock) {
                current(); requireNotNull(listener); require(listener in listeners || listeners.size < 128); listeners.add(listener); Unit
            }
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = synchronized(lock) { listeners.remove(listener); Unit }

            private inner class PrivateEditor : SharedPreferences.Editor {
                private var clear = false
                private val edits = linkedMapOf<String, JsonElement?>()
                private fun put(name: String?, type: String, value: JsonElement?): SharedPreferences.Editor {
                    val checked = checkedName(requireNotNull(name)); require(checked in edits || edits.size < 4096)
                    edits[checked] = value?.let { buildJsonObject { put("type", type); put("value", it) }.also { decode(it) } }; return this
                }
                override fun putString(key: String?, value: String?) = put(key, "string", value?.let(::JsonPrimitive))
                override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, "set", values?.toSortedSet()?.let { JsonArray(it.map(::JsonPrimitive)) })
                override fun putInt(key: String?, value: Int) = put(key, "int", JsonPrimitive(value))
                override fun putLong(key: String?, value: Long) = put(key, "long", JsonPrimitive(value))
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { require(value.isFinite()); return put(key, "float", JsonPrimitive(value)) }
                override fun putBoolean(key: String?, value: Boolean) = put(key, "boolean", JsonPrimitive(value))
                override fun remove(key: String?) = put(key, "string", null)
                override fun clear(): SharedPreferences.Editor { clear = true; return this }
                override fun apply() { if (!commit()) throw IOException("Native private settings could not be saved") }
                override fun commit(): Boolean {
                    val notifications = synchronized(lock) {
                        current()
                        val root = root()
                        val names = root.getValue("names").extensionObject().toMutableMap()
                        val before = names[name]?.extensionObject() ?: JsonObject(emptyMap())
                        val updated = (if (clear) emptyMap() else before).toMutableMap()
                        edits.forEach { (key, value) -> if (value == null) updated.remove(key) else updated[key] = value }
                        val changed = (before.keys + updated.keys).filter { before[it] != updated[it] }
                        if (changed.isEmpty()) return true
                        if (updated.isEmpty()) names.remove(name) else names[name] = JsonObject(updated)
                        require(names.size <= 256 && names.values.sumOf { it.extensionObject().size } <= 4096)
                        val revision = root.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER)
                        val next = if (writePurpose == NativePreferencePurpose.USER_SETTINGS) (revision + 1).also { require(it <= MAX_EXTENSION_INTEGER) } else revision
                        val bytes = extensionCanonical(buildJsonObject { put("schema", 1); put("configurationRevision", next); put("names", JsonObject(names)) })
                        require(bytes.size <= MAX_BYTES)
                        check(!frozen) { "Native staged settings are frozen for commit" }
                        if (stagedRoot != null) stagedRoot = extensionJson(bytes, MAX_BYTES)
                        else try { store(profile, packageKey).save(bytes.toString(Charsets.UTF_8)) }
                        catch (_: IOException) { return false }
                        configuration = next
                        if (next != revision && stagedRoot == null) _configurationChanges.value += 1
                        val recipients = leases.filter { it.profile == profile && it.packageKey == packageKey && it.configuration == next }
                            .filter { if (stagedRoot != null) it === this@NativePreferenceContext else it.stagedRoot == null }
                            .flatMap { it.preferences.values.filter { prefs -> prefs.name == name } }.map { it to it.listeners.toList() }
                        changed to recipients
                    }
                    val notify = Runnable {
                        for ((preferences, listeners) in notifications.second) for (listener in listeners) for (key in notifications.first) {
                            // Late native listeners must not run against another profile's SDK context.
                            preferences.deliver(listener, key)
                        }
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else Handler(Looper.getMainLooper()).post(notify)
                    return true
                }
            }

            private fun deliver(listener: SharedPreferences.OnSharedPreferenceChangeListener, key: String) {
                val current = synchronized(lock) {
                    try { root(); listener in listeners } catch (_: Exception) { false }
                }
                if (current) listener.onSharedPreferenceChanged(this, key)
            }
        }
    }

    private fun checkedName(value: String) = NativePreferenceValues.name(value)
    private fun decode(raw: JsonElement) = NativePreferenceValues.decode(raw)

    private companion object { const val MAX_BYTES = 256 * 1024; const val JOURNAL_BYTES = 640 * 1024; val STORE_LOCK = Any() }
}
