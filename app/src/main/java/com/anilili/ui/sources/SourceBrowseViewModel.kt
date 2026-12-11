package com.anilili.ui.sources

import androidx.lifecycle.ViewModel
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.model.MediaKind
import com.anilili.data.reading.*
import com.anilili.data.settings.SettingsStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class SourceNovelReaderState(val unit: SourceMediaUnit, val preview: Boolean,
    val document: NovelDocument? = null, val offset: Int = 0, val previous: SourceMediaUnit? = null, val next: SourceMediaUnit? = null,
    val chapterLabel: String = "")

internal data class SourceBrowseState(
    val query: String = "", val submittedQuery: String = "", val items: List<SourceMediaItem> = emptyList(),
    val page: Int = 0, val more: Boolean = false, val busy: Boolean = false,
    val detailsOpen: Boolean = false, val detail: SourceMediaDetail? = null, val units: List<SourceMediaUnit>? = null,
    val reader: SourceNovelReaderState? = null,
    val message: String? = null,
)

internal fun SourceBrowseState.withPage(result: SourceMediaPage, number: Int, hideAdult: Boolean): SourceBrowseState {
    val visible = result.items.filter { !hideAdult || it.isAdult == false }
    val merged = ((if (number == 1) emptyList() else items) + visible).associateBy { it.ref.target }.values.toList()
    // shortcut: retain 2,000 catalogue rows per window; use search to narrow larger listings.
    val limited = merged.size >= 2000 || number >= 10_000
    val sourceHasMore = result.hasMore ?: result.items.isNotEmpty()
    return copy(items = merged.take(2000), page = number, more = sourceHasMore && !limited && number < 10_000,
        message = if (limited && sourceHasMore) "Narrow your search to see additional results." else null)
}

internal class SourceBrowseViewModel(private val owner: String,
    private val catalogue: SourceCatalogRepository = AppGraph.sourceCatalog) : ViewModel() {
    init { require(EXTENSION_HASH.matches(owner)) }
    private val _state = MutableStateFlow(SourceBrowseState())
    val state = _state.asStateFlow()
    private val visible = MutableStateFlow(false)
    private var work: Job? = null
    private var generation = 0L
    private var resultStamp: Pair<String?, Long>? = null
    private val route = "source-browse:$owner"
    private val progress = NovelProgressWriter(viewModelScope, accept = { stamp() == it.stamp }, save = {
        AppGraph.readingProgress.save(it.profileId, it.media, it.unitId, it.permille, 1000,
            privateSession = false, textOffset = it.offset, textRevision = it.revision)
    }, failed = { _state.update { it.copy(message = "Reading progress could not be saved. Check available storage and try again.") } })

    init {
        viewModelScope.launch {
            SettingsStore.awaitLoaded()
            val categoryAndVisibility = combine(SettingsStore.preferDub, SettingsStore.hideAdultContent) { _, _ -> Unit }
            val invalidations = combine(AppGraph.sourceRegistry.changes, SettingsStore.extensionConfigurationRevision,
                SettingsStore.extensionSourceChoices, categoryAndVisibility, Profiles.activeId) { _, _, _, _, _ -> Unit }
            combine(visible, invalidations) { active, _ -> active }.collect { active -> if (active) refresh() }
        }
    }

    private fun stamp() = Profiles.activeId.value to SettingsStore.extensionConfigurationRevision.value
    fun show() { visible.value = true }
    fun stop() {
        progress.flush()
        visible.value = false; generation++; work?.cancel(); work = null; resultStamp = null
        _state.value = SourceBrowseState()
    }
    fun query(value: String) { _state.update { it.copy(query = value.take(512)) } }

    private fun launch(failure: String, operation: suspend (Long, Pair<String?, Long>) -> Unit) {
        if (!visible.value) return
        val number = ++generation
        val snapshot = stamp()
        work?.cancel()
        _state.update { it.copy(busy = true, message = null) }
        work = viewModelScope.launch {
            try { operation(number, snapshot) }
            catch (_: TimeoutCancellationException) { if (current(number, snapshot)) _state.update { it.copy(message = failure) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current(number, snapshot)) _state.update { it.copy(message = failure) } }
            finally { if (current(number, snapshot)) _state.update { it.copy(busy = false) } }
        }
    }
    private fun current(number: Long, snapshot: Pair<String?, Long>) = visible.value && generation == number && stamp() == snapshot

    fun refresh() { load(1, _state.value.query.trim()) }
    fun more() {
        val before = _state.value
        if (!before.busy && before.more) load(before.page + 1, before.submittedQuery)
    }
    private fun load(page: Int, query: String) {
        val number = if (page > 1 && resultStamp != stamp()) 1 else page
        if (number == 1) {
            progress.flush()
            _state.update { it.copy(items = emptyList(), page = 0, more = false, detailsOpen = false, detail = null, units = null, reader = null, submittedQuery = query) }
        }
        launch("The catalogue could not be loaded. Refresh or return to Sources to review this package and its settings.") { epoch, snapshot ->
            val category = if (SettingsStore.preferDub.value) "dub" else "sub"
            val result = if (query.isNotEmpty()) catalogue.search(owner, route, query, number, category) else {
                try { catalogue.popular(owner, route, number, category) }
                catch (_: SourceMethodUnavailable) { catalogue.search(owner, route, "", number, category) }
            }
            if (current(epoch, snapshot)) {
                resultStamp = snapshot
                _state.update { it.withPage(result, number, SettingsStore.hideAdultContent.value).copy(submittedQuery = query) }
            }
        }
    }

    fun select(item: SourceMediaItem) {
        if (resultStamp != stamp()) { refresh(); return }
        _state.update { it.copy(detailsOpen = true, detail = null, units = null) }
        launch("Details could not be loaded. Return to the results or refresh the source catalogue.") { epoch, snapshot ->
            val detail = catalogue.detail(owner, route, item, if (SettingsStore.preferDub.value) "dub" else "sub")
            if (current(epoch, snapshot)) _state.update { it.copy(detail = detail, units = detail.units) }
        }
    }
    fun chapters() {
        val item = _state.value.detail?.item ?: return
        launch("The source's chapter or episode list could not be loaded.") { epoch, snapshot ->
            val units = catalogue.units(owner, route, item, if (SettingsStore.preferDub.value) "dub" else "sub")
            if (current(epoch, snapshot)) _state.update { it.copy(units = units) }
        }
    }
    fun back() {
        progress.flush()
        generation++; work?.cancel(); work = null
        if (_state.value.reader != null) {
            _state.update { it.copy(reader = null, busy = false, message = null) }
            return
        }
        _state.update { it.copy(detailsOpen = false, detail = null, units = null, busy = false, message = null) }
    }

    fun readNovel(unit: SourceMediaUnit, preview: Boolean = false) {
        if (unit.media.kind != MediaKind.NOVEL || unit.unavailable != null || unit !in _state.value.units.orEmpty() || resultStamp != stamp()) return
        val previousSave = progress.flush()
        val chapters = _state.value.units.orEmpty()
        _state.update { it.copy(reader = SourceNovelReaderState(unit, preview)) }
        launch("This chapter could not be loaded. Retry or return to the chapter list.") { epoch, snapshot ->
            try { previousSave?.await() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current(epoch, snapshot)) _state.update { it.copy(message = "The previous position could not be saved. Check available storage.") }
            }
            val text = catalogue.text(owner, route, unit)
            val reader = withContext(Dispatchers.Default) {
                val document = novelDocument(text.text)
                val ordered = ascendingReadingChapters(chapters)
                val index = ordered.indexOf(unit)
                SourceNovelReaderState(unit, preview, document,
                    previous = adjacentReadingChapter(ordered, index, -1)?.let(ordered::get),
                    next = adjacentReadingChapter(ordered, index, 1)?.let(ordered::get),
                    chapterLabel = "Chapter ${readingChapterNumber(ordered, index)} of ${readingChapterCount(ordered)}")
            }
            val document = reader.document!!
            val (permille, offset) = AppGraph.readingProgress.novelResume(unit.profileId, unit.media, unit.unitId, document.revision)
            AppGraph.sourceSessions.requireCurrent(requireNotNull(text.authority))
            val anchor = (offset ?: (permille.toLong() * document.length / 1000).toInt()).coerceIn(0, document.length)
            if (current(epoch, snapshot)) _state.update { it.copy(reader = SourceNovelReaderState(unit, preview, document, anchor,
                reader.previous, reader.next, reader.chapterLabel)) }
        }
    }

    fun readerPosition(unit: SourceMediaUnit, offset: Int, permille: Int) {
        val reader = _state.value.reader ?: return
        val document = reader.document ?: return
        if (reader.unit !== unit || reader.preview || !document.hasContent || !visible.value || resultStamp != stamp()) return
        progress.position(NovelProgressMark(unit.profileId, unit.media, unit.unitId, document.revision,
            offset.coerceIn(0, document.length), permille.coerceIn(0, 1000), stamp()))
    }
}
