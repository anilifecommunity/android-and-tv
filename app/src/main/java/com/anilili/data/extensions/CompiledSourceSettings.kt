package com.anilili.data.extensions

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.config.ConfigKey

/** Typed fields use the same encrypted source namespace as the parser; no second preference store. */
internal class CompiledSourceSettingsVisit internal constructor(
    private val owner: NativeSourcePreferences.NativePreferenceContext, private val sourceName: String,
    keys: List<ConfigKey<*>>, private val verify: suspend () -> Unit,
    private val transaction: suspend (suspend () -> Unit) -> Unit, private val release: suspend () -> Unit,
) {
    private val mutex = Mutex()
    private var closed = false
    private val stamp = owner.stamp()
    private val declarations = keys.toList().also {
        require(it.size <= 128 && it.map { key -> key.key }.distinct().size == it.size)
    }
    private val preferences = owner.getSharedPreferences(KotatsuSourceConfig.namespace(sourceName), Context.MODE_PRIVATE)
    private val config = KotatsuSourceConfig(owner, sourceName)
    val schema = SourceSettingsSchema(declarations.map { key ->
        config.get(key) // reject corrupt persisted types/values rather than offering destructive defaults
        val label = when (key) {
            is ConfigKey.Domain -> "Source domain"
            is ConfigKey.UserAgent -> "User agent"
            is ConfigKey.PreferredImageServer -> "Image server (blank uses source default)"
            is ConfigKey.ShowSuspiciousContent -> "Show potentially restricted content"
            is ConfigKey.SplitByTranslations -> "Separate translations"
            is ConfigKey.DisableUpdateChecking -> "Disable automatic chapter update checks"
            is ConfigKey.InterceptCloudflare -> "Use source browser interaction"
        }
        val default = key.defaultValue.let { when (it) {
            null -> JsonPrimitive("")
            is String -> JsonPrimitive(it)
            is Boolean -> JsonPrimitive(it)
            else -> error("Unsupported Comics setting")
        } }
        SourceSetting(key.key, label, if (key.defaultValue is Boolean) SourceSettingType.BOOL else SourceSettingType.TEXT,
            default, emptyList())
    }, 0)
    val values: JsonObject = run {
        val stored = preferences.all
        buildJsonObject { declarations.forEach { key ->
            if (key.key in stored) put(key.key, when (val value = stored[key.key]) {
                is String -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> error("Invalid Comics setting type")
            })
        } }
    }

    suspend fun save(edited: JsonObject): Unit = withContext(Dispatchers.IO) { mutex.withLock {
        check(!closed)
        require(edited.keys.all { name -> declarations.any { it.key == name } })
        require(extensionCanonical(edited).size <= 256 * 1024)
        // Validate the entire batch before creating its editor or changing any durable key.
        val changes = declarations.associate { key -> key.key to edited[key.key]?.let { value ->
            val primitive = value as? JsonPrimitive ?: error("Invalid Comics setting")
            when (key) {
                is ConfigKey.Domain, is ConfigKey.UserAgent, is ConfigKey.PreferredImageServer -> {
                    require(primitive.isString)
                    val text = primitive.content
                    require(text.length <= 4096 && Charsets.UTF_8.newEncoder().canEncode(text)
                        && text.none { it < ' ' || it == '\u007f' })
                    if (key is ConfigKey.Domain) require(text.isNotBlank())
                    text.takeUnless { key is ConfigKey.PreferredImageServer && it.isEmpty() }
                }
                else -> { require(!primitive.isString); requireNotNull(primitive.booleanOrNull) }
            }
        } }
        transaction {
            verify(); owner.requireStamp(stamp)
            val editor = preferences.edit()
            changes.forEach { (key, value) -> when (value) {
                null -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Invalid Comics setting")
            } }
            check(editor.commit()) { "Comics settings could not be saved" }
            owner.requireCurrent(); currentCoroutineContext().ensureActive()
        }
    } }

    suspend fun closeAndJoin(): Unit = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        if (!closed) {
            closed = true
            try { owner.close() } finally { release() }
        }
    } }
    override fun toString() = "CompiledSourceSettingsVisit"
}
