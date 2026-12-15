package com.anilili.data.library

import android.content.Context
import android.content.SharedPreferences
import com.anilili.diagnostics.DiagnosticsLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The user's own past search terms, most-recent first. Local-only (no account), persisted as a
 * JSON string list in SharedPreferences and exposed as a StateFlow so the search screen reacts.
 * Mirrors [LibraryStore]'s shape deliberately.
 */
object SearchHistoryStore {
    private const val PREFS = "anilili_search_history"
    private const val KEY = "queries"
    private const val MAX_ENTRIES = 12

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var prefs: SharedPreferences

    private val _history = MutableStateFlow<List<String>>(emptyList())
    val history = _history.asStateFlow()

    /** Existing preference-file format for an inactive recovery profile; no live store is opened. */
    internal fun inactiveBackupXml(queries: List<String>): String {
        val clean = queries.map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }.take(MAX_ENTRIES)
        val output = java.io.StringWriter()
        android.util.Xml.newSerializer().apply {
            setOutput(output); startDocument("UTF-8", true)
            startTag(null, "map"); startTag(null, "string"); attribute(null, "name", KEY)
            text(json.encodeToString(ListSerializer(String.serializer()), clean))
            endTag(null, "string"); endTag(null, "map"); endDocument()
        }
        return output.toString()
    }

    @Synchronized fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _history.value = runCatching {
            prefs.getString(KEY, null)?.let { json.decodeFromString(ListSerializer(String.serializer()), it) }
        }.getOrNull().orEmpty()
    }

    /**
     * Record a term the user actually searched. Blank and whitespace-only terms are ignored; an
     * existing entry moves to the front rather than duplicating, so the list reads as "most recent"
     * without the same query appearing twice.
     */
    @Synchronized fun record(query: String) {
        if (com.anilili.data.privacy.IncognitoMode.on) return
        val term = query.trim()
        if (term.isEmpty() || !::prefs.isInitialized) return
        val next = (listOf(term) + _history.value.filterNot { it.equals(term, ignoreCase = true) })
            .take(MAX_ENTRIES)
        if (next == _history.value) return
        _history.value = next
        persist(next)
    }

    @Synchronized fun remove(query: String) {
        if (!::prefs.isInitialized) return
        val next = _history.value.filterNot { it.equals(query.trim(), ignoreCase = true) }
        if (next == _history.value) return
        _history.value = next
        persist(next)
    }

    /**
     * Merge terms from a device backup behind the ones searched here, and report how many landed.
     *
     * This device's own recent searches stay in front: whatever was typed on this handset an hour
     * ago is more useful than what another device searched last week, and the list is short enough
     * ([MAX_ENTRIES]) that a restore would otherwise push every local term off the end of it.
     */
    @Synchronized fun restore(queries: List<String>): Int {
        if (!::prefs.isInitialized) return 0
        val current = _history.value
        val incoming = queries.map(String::trim).filter(String::isNotEmpty)
        val next = (current + incoming)
            .distinctBy { it.lowercase() }
            .take(MAX_ENTRIES)
        if (next == current) return 0
        _history.value = next
        persist(next)
        return next.size - current.size
    }

    /** Restore publishes only after this existing preference file confirms its durable write. */
    internal suspend fun restoreDurably(queries: List<String>): Int = withContext(Dispatchers.IO) {
        synchronized(this@SearchHistoryStore) {
            check(::prefs.isInitialized) { "Search history is not ready" }
            val current = _history.value
            val next = (current + queries.map(String::trim).filter(String::isNotEmpty))
                .distinctBy { it.lowercase() }.take(MAX_ENTRIES)
            if (next == current) return@synchronized 0
            val previous = prefs.getString(KEY, null)
            if (!prefs.edit().putString(KEY, json.encodeToString(ListSerializer(String.serializer()), next)).commit()) {
                val rollback = prefs.edit()
                if (previous == null) rollback.remove(KEY) else rollback.putString(KEY, previous)
                rollback.apply() // Restore SharedPreferences' optimistic in-memory view; no success is published.
                throw java.io.IOException("Search history could not be saved")
            }
            _history.value = next
            next.size - current.size
        }
    }

    @Synchronized fun clear() {
        if (!::prefs.isInitialized) return
        _history.value = emptyList()
        persist(emptyList())
    }

    private fun persist(entries: List<String>) {
        runCatching {
            prefs.edit().putString(KEY, json.encodeToString(ListSerializer(String.serializer()), entries)).apply()
        }.onFailure { DiagnosticsLog.throwable("SearchHistoryStore persist failed", it) }
    }
}
