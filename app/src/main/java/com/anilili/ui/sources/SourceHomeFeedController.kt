package com.anilili.ui.sources

import com.anilili.data.extensions.SourceHomeSection
import com.anilili.data.extensions.SourceCatalogContinuation
import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.extensions.SourceMediaPage
import com.anilili.data.settings.ContentSelection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun sourceHomeItemKey(item: SourceMediaItem) = "${item.ref.kind.name}:${item.ref.mediaKey}"

internal data class SourceHomeFeedRow(
    val key: String,
    val label: String,
    val section: SourceHomeSection?,
    val content: SourceBrowseState = SourceBrowseState(),
    val seen: Set<String> = emptySet(),
    val loading: Boolean = false,
    val failure: String? = null,
)

internal data class SourceHomeFeedState(
    val rows: List<SourceHomeFeedRow> = emptyList(),
    val discovering: Boolean = false,
    val failure: String? = null,
)

/** Main-thread feed owner. Only demanded rows execute; retired work cannot publish. */
internal class SourceHomeFeedController(
    parentScope: CoroutineScope,
    private val profile: String,
    private val selection: ContentSelection,
    private val hideAdult: Boolean,
    private val sections: suspend () -> List<SourceHomeSection>,
    private val fetch: suspend (SourceHomeSection?, Int, SourceCatalogContinuation?) -> SourceMediaPage,
) : AutoCloseable {
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifetime)
    // One selected source, one fetch at a time, including queued offscreen rows.
    private val gate = Semaphore(1)
    private val _state = MutableStateFlow(SourceHomeFeedState())
    val state = _state.asStateFlow()
    private val pages = mutableMapOf<String, Job>()
    private val visibleRows = mutableMapOf<String, Int>()
    private var discovery: Job? = null
    private var discovered = false
    private var active = false
    private var generation = 0L

    fun setActive(value: Boolean) {
        if (!lifetime.isActive || value == active) return
        active = value
        if (value) {
            if (!discovered) discover()
        } else {
            generation++
            discovery?.cancel(); discovery = null
            pages.values.forEach { it.cancel() }; pages.clear()
            _state.update { it.copy(discovering = false, rows = it.rows.map { row -> row.copy(loading = false) }) }
        }
    }

    fun refresh() {
        generation++
        discovery?.cancel(); discovery = null
        pages.values.forEach { it.cancel() }; pages.clear()
        discovered = false
        _state.value = SourceHomeFeedState()
        if (active) discover()
    }

    private fun current(epoch: Long) = active && lifetime.isActive && generation == epoch

    /** Hero and rail may demand the same row; only its final viewport release cancels pending IO. */
    fun retainRow(key: String): AutoCloseable {
        visibleRows[key] = (visibleRows[key] ?: 0) + 1
        request(key)
        var closed = false
        return AutoCloseable {
            if (!closed) {
                closed = true
                val count = (visibleRows[key] ?: 1) - 1
                if (count > 0) visibleRows[key] = count else {
                    visibleRows.remove(key)
                    pages.remove(key)?.cancel()
                    updateRow(key) { it.copy(loading = false) }
                }
            }
        }
    }

    private fun discover() {
        if (!active || discovery != null) return
        val epoch = generation
        _state.update { it.copy(discovering = true, failure = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val declared = gate.withPermit { sections() }
                currentCoroutineContext().ensureActive()
                check(declared.all { it.authority.profileId == profile }) { "Catalogue profile changed" }
                check(declared.size <= 128 && declared.distinctBy { it.id }.size == declared.size)
                if (!current(epoch)) return@launch
                discovered = true
                _state.value = SourceHomeFeedState(rows = if (declared.isEmpty())
                    listOf(SourceHomeFeedRow("popular", "Popular", null))
                else declared.map { SourceHomeFeedRow(it.id, it.label, it) })
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (current(epoch)) _state.update { it.copy(failure = "This catalogue could not be loaded. Retry or choose another source.") }
            } finally {
                if (current(epoch)) { discovery = null; _state.update { it.copy(discovering = false) } }
            }
        }
        discovery = job
        job.start()
    }

    fun request(key: String, append: Boolean = false, retry: Boolean = false) {
        val row = _state.value.rows.firstOrNull { it.key == key } ?: return
        if (!active || key in pages || (!retry && row.failure != null) ||
            (!append && row.content.page > 0) || (append && row.content.page > 0 && !row.content.more)) return
        val epoch = generation
        val number = row.content.page + 1
        updateRow(key) { it.copy(loading = true, failure = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = gate.withPermit { fetch(row.section, number, row.content.continuation) }
                currentCoroutineContext().ensureActive()
                check(result.items.all { it.profileId == profile }) { "Catalogue profile changed" }
                if (!current(epoch)) return@launch
                updateRow(key) { before ->
                    val incoming = result.items.map(::sourceHomeItemKey).toSet()
                    val novel = incoming - before.seen
                    // Track raw identities, not visible cards: an entirely filtered page is not exhaustion.
                    val seen = before.seen + incoming
                    val repeated = number > 1 && incoming.isNotEmpty() && novel.isEmpty()
                    val bounded = seen.size >= 2000
                    val content = before.content.withPage(result, number, hideAdult, selection)
                    before.copy(content = content.copy(more = content.more && !repeated && !bounded,
                        message = if (bounded && content.more) "Narrow your search to see additional results." else content.message),
                        seen = seen.take(2000).toSet(), loading = false, failure = null)
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (current(epoch)) updateRow(key) { it.copy(failure = "Titles could not be loaded. Retry this page.") }
            } finally {
                if (current(epoch) && pages[key] === currentCoroutineContext()[Job]) {
                    pages.remove(key); updateRow(key) { it.copy(loading = false) }
                }
            }
        }
        pages[key] = job
        job.start()
    }

    private fun updateRow(key: String, change: (SourceHomeFeedRow) -> SourceHomeFeedRow) =
        _state.update { it.copy(rows = it.rows.map { row -> if (row.key == key) change(row) else row }) }

    override fun close() {
        setActive(false)
        lifetime.cancel()
    }
}
