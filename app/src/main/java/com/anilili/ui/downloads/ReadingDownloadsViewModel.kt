package com.anilili.ui.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.reading.*
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.playback.PublishedFile
import com.anilili.ui.sources.SourceImageReaderState
import com.anilili.ui.sources.SourceImageStrip
import com.anilili.ui.sources.SourceNovelReaderState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val OFFLINE_ORDINAL = Regex("-?[0-9]+(?:\\.[0-9]+)?")

/** No network locator is needed to read owned bytes or restore their original unit/page identity. */
internal fun ReadingDownload.offlineUnit(profile: String) = SourceMediaUnit(profile, null, ref, unitId, "", title,
    sourceOrdinal?.takeIf { it.length <= 64 && OFFLINE_ORDINAL.matches(it) }, null, null, null, null, null, null, null)

internal data class ReadingDownloadsState(val rows: List<ReadingDownload> = emptyList(), val total: Long = 0, val offset: Int = 0,
    val loading: Boolean = true, val busy: Boolean = false, val reader: SourceImageReaderState? = null,
    val message: String? = null, val saveFailed: Boolean = false, val account: AccountScope? = null, val unavailable: Set<String> = emptySet(),
    val novel: SourceNovelReaderState? = null, val exportChapters: List<ReadingDownload> = emptyList(),
    val exportProgress: String? = null, val exported: PublishedFile? = null)

internal class ReadingDownloadsViewModel(
    private val database: MediaDatabase = AppGraph.mediaDatabase,
    private val files: ReadingChapterFiles = AppGraph.readingChapterFiles,
    private val downloads: ReadingDownloadStore = AppGraph.readingDownloads,
    private val progress: ReadingProgressStore = AppGraph.readingProgress,
    private val profile: StateFlow<String?> = Profiles.activeId,
    private val hideAdult: StateFlow<Boolean> = SettingsStore.hideAdultContent,
    private val ready: suspend () -> Unit = { SettingsStore.awaitLoaded() },
    private val exporter: suspend (AccountScope, List<ReadingDownload>, Boolean, (Int, Int) -> Unit) -> PublishedFile = { account, chapters, numbers, progress ->
        AppGraph.readingNovelExport.save(account, chapters, numbers, progress)
    },
) : ViewModel() {
    private val _state = MutableStateFlow(ReadingDownloadsState())
    val state = _state.asStateFlow()
    private val offset = MutableStateFlow(0)
    private val visible = MutableStateFlow(false)
    private var owner: AccountScope? = null
    private var epoch = 0L
    private var operation: Job? = null
    private var chapterRecords = emptyList<ReadingDownload>()
    private var currentRecord: ReadingDownload? = null
    private val availability = mutableMapOf<ReadingDownload, Boolean>()
    private fun displayedRecords(): List<ReadingDownload> {
        val chapters = state.value.reader?.strip?.snapshot?.value?.chapters ?: return listOfNotNull(currentRecord)
        return chapters.mapNotNull { chapter -> chapterRecords.singleOrNull { it.unitId == chapter.unit.unitId && it.ref.target == chapter.unit.media.target } }
    }
    private fun stamp() = profile.value to epoch
    private val writer = ReadingProgressWriter<ImageProgressMark>(viewModelScope,
        accept = { it.stamp == stamp() && it.account == owner },
        save = {
            progress.save(it.profileId, it.media, it.unitId, it.page, it.total, privateSession = it.privateSession,
                pageFraction = it.fraction, pageId = it.pageId, account = it.account, history = it.history, origin = it.origin)
            _state.update { value -> value.copy(saveFailed = false, message = if (value.saveFailed) null else value.message) }
        },
        failed = { _state.update { it.copy(saveFailed = true, message = "Reading progress could not be saved. Check storage and retry.") } })
    private val novelWriter = ReadingProgressWriter<NovelProgressMark>(viewModelScope,
        accept = { it.stamp == stamp() && it.account == owner },
        save = {
            progress.save(it.profileId, it.media, it.unitId, it.permille, 1000, privateSession = it.privateSession,
                textOffset = it.offset, textRevision = it.revision, account = it.account, novelImageAnchor = it.imageAnchor, history = it.history, origin = it.origin)
            _state.update { value -> value.copy(saveFailed = false, message = if (value.saveFailed) null else value.message) }
        },
        failed = { _state.update { it.copy(saveFailed = true, message = "Reading progress could not be saved. Check storage and retry.") } })

    init {
        viewModelScope.launch {
            ready()
            database.physicalProgressChanges.collectLatest {
                try {
                val before = state.value
                val novel = before.novel; val images = before.reader
                val novelChanged = novel != null && !progress.isProgressCurrent(novel.unit.profileId, novel.unit.media, novel.origin)
                val imagesChanged = images != null && !progress.isProgressCurrent(images.unit.profileId, images.unit.media, images.origin)
                if ((novelChanged || imagesChanged) && state.value.novel === novel && state.value.reader === images) {
                    epoch++; retireReader()
                    _state.update { it.copy(message = "This title was restored. Reopen the saved chapter to use its restored position.") }
                }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { _state.update { it.copy(message = "The saved position could not be checked. Check storage and reopen the saved chapter.") } }
            }
        }
        viewModelScope.launch {
        ready()
        combine(database.changes, profile, hideAdult, offset, visible) { _, selected, hide, start, active ->
            if (active) Triple(selected ?: "default", hide, start) else null
        }.collectLatest { value ->
                if (value == null) return@collectLatest
                val (selected, hide, start) = value
                if (owner?.profileId != selected) {
                    epoch++; retireReader(); owner = null; offset.value = 0; availability.clear()
                    _state.update { it.copy(rows = emptyList(), total = 0, account = null, loading = true, message = null) }
                }
                try {
                    val account = database.accountScope(selected)
                    if (account != owner) {
                        epoch++; retireReader(); owner = account; availability.clear()
                        _state.update { it.copy(rows = emptyList(), total = 0, account = null, loading = true, message = null) }
                    }
                    if (hide && displayedRecords().any { it.isAdult == true }) { epoch++; retireReader() }
                    val total = downloads.count(account, hideAdult = hide)
                    if (start > 0 && start >= total) { offset.value = ((total - 1).coerceAtLeast(0) / 100 * 100).toInt(); return@collectLatest }
                    val rows = downloads.page(account, start, 100, hideAdult = hide)
                    val contentRows = rows.map { it.withoutCleanupReceipt() }
                    availability.keys.retainAll(contentRows.toSet())
                    for (index in rows.indices) {
                        val row = rows[index]; val key = contentRows[index]
                        if (row.status == ReadingDownloadStatus.DONE && key !in availability) availability[key] = files.available(account, row)
                    }
                    val displayed = currentRecord
                    for (record in displayedRecords()) {
                        val persisted = downloads.get(account, record.id)
                        if (currentRecord === displayed && persisted?.withoutCleanupReceipt() != record.withoutCleanupReceipt()) { epoch++; retireReader(); break }
                    }
                    _state.update { it.copy(rows = rows, total = total, offset = start, loading = false, account = account,
                        unavailable = availability.filterValues { present -> !present }.keys.map { row -> row.id }.toSet()) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { _state.update { it.copy(rows = emptyList(), loading = false, message = "Reading downloads could not be loaded. Check your profile and storage.") } }
            }
    } }

    fun page(step: Int) {
        if (state.value.busy || step !in setOf(-1, 1)) return
        val next = (offset.value + step * 100).coerceAtLeast(0)
        if (next == 0 || next < state.value.total) offset.value = next
    }

    private fun retireReader() {
        operation?.cancel(); operation = null
        _state.value.reader?.close()
        _state.value.novel?.images?.close()
        chapterRecords = emptyList(); currentRecord = null
        _state.update { it.copy(reader = null, novel = null, busy = false, saveFailed = false, exportChapters = emptyList(), exportProgress = null, exported = null) }
    }

    private suspend fun requireOwner(account: AccountScope, mark: Pair<String?, Long>) {
        check(mark == stamp() && owner == account && (profile.value ?: "default") == account.profileId)
        database.transaction(account.profileId) { requireAccountScope(account) }
        check(mark == stamp())
    }

    fun prepareExport(record: ReadingDownload) {
        val account = owner ?: return
        if (state.value.busy || record.ref.kind != MediaKind.NOVEL || record.status != ReadingDownloadStatus.DONE) return
        val mark = stamp(); _state.update { it.copy(busy = true, message = null, exported = null) }
        operation = viewModelScope.launch {
            try {
                requireOwner(account, mark)
                val siblings = downloads.siblings(account, record, hideAdult.value)
                check(siblings.isNotEmpty())
                val ordered = withContext(Dispatchers.Default) {
                    val byUnit = siblings.associateBy { it.unitId }
                    ascendingReadingChapters(siblings.map { it.offlineUnit(account.profileId) }).map { requireNotNull(byUnit[it.unitId]) }
                }
                requireOwner(account, mark)
                _state.update { it.copy(exportChapters = ordered) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (mark == stamp()) _state.update { it.copy(message = "Downloaded chapters could not be loaded for export.") } }
            finally { if (mark == stamp()) _state.update { it.copy(busy = false) } }
        }
    }

    fun dismissExport() { if (!state.value.busy) _state.update { it.copy(exportChapters = emptyList()) } }

    fun export(ids: Set<String>, includeNumber: Boolean) {
        val account = owner ?: return
        if (state.value.busy || ids.isEmpty()) return
        val chapters = state.value.exportChapters.filter { it.id in ids }
        if (chapters.size != ids.size) return
        val mark = stamp(); _state.update { it.copy(busy = true, exportChapters = emptyList(), exportProgress = "Preparing EPUB", message = null) }
        operation = viewModelScope.launch {
            try {
                requireOwner(account, mark)
                val file = exporter(account, chapters, includeNumber) { done, total ->
                    if (mark == stamp()) _state.update { it.copy(exportProgress = "Exporting $done of $total chapters") }
                }
                requireOwner(account, mark)
                _state.update { it.copy(exported = file) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (mark == stamp()) _state.update { it.copy(message = "EPUB export failed. Check the selected save location, storage permission and downloaded files, then retry.") } }
            finally { if (mark == stamp()) _state.update { it.copy(busy = false, exportProgress = null) } }
        }
    }

    fun cancelExport() { if (state.value.exportProgress != null) operation?.cancel() }

    fun open(record: ReadingDownload) {
        val account = owner ?: return
        if (state.value.busy || record.status != ReadingDownloadStatus.DONE) return
        val mark = stamp()
        val privateSession = com.anilili.data.privacy.IncognitoMode.on
        _state.update { it.copy(busy = true, message = null) }
        operation = viewModelScope.launch {
            var opened: ReadingChapterSource? = null
            try {
                try { flush() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { _state.update { it.copy(saveFailed = true, message = "Save the current position before opening another chapter, or choose Leave without saving.") }; return@launch }
                requireOwner(account, mark)
                _state.value.reader?.closeAndJoin()
                _state.value.novel?.images?.closeAndJoin()
                _state.update { it.copy(reader = null, novel = null) }
                val current = requireNotNull(downloads.get(account, record.id))
                check(current.status == ReadingDownloadStatus.DONE && !(hideAdult.value && current.isAdult == true))
                opened = files.source(account, current) {
                    requireOwner(account, mark)
                    check(downloads.get(account, current.id)?.withoutCleanupReceipt() == current.withoutCleanupReceipt() && !(hideAdult.value && current.isAdult == true))
                }
                val session = requireNotNull(opened)
                val siblings = downloads.siblings(account, current, hideAdult.value)
                val units = withContext(Dispatchers.Default) { ascendingReadingChapters(siblings.map { it.offlineUnit(account.profileId) }) }
                val selected = units.single { it.unitId == current.unitId }
                val index = units.indexOf(selected)
                val label = "Saved chapter ${index + 1} of ${units.size}"
                val origin = progress.captureProgressOrigin(account)
                if (current.ref.kind == MediaKind.NOVEL) {
                    val text = session.text()
                    val document = withContext(Dispatchers.Default) {
                        val descriptor = requireNotNull(session.manifest.text)
                        novelDocument(text, descriptor.styles, descriptor.illustrations)
                    }
                    val (permille, offset) = progress.novelResume(account.profileId, current.ref, current.unitId, document.revision)
                    val ids = session.manifest.pages.map { it.pageId }
                    val imageAnchor = progress.novelImageResume(account.profileId, current.ref, current.unitId, document.revision, ids)
                        ?: document.imageAnchorAt(permille)
                    val anchor = (offset ?: (permille.toLong() * document.length / 1000).toInt()).coerceIn(0, document.length)
                    val images = if (ids.isEmpty()) null else SourceImageReaderState(selected, false, pageIds = ids, account = account, chapterSource = session)
                    requireOwner(account, mark); session.validate()
                    check(progress.isProgressCurrent(account.profileId, current.ref, origin))
                    if (images == null) session.closeAndJoin()
                    chapterRecords = siblings; currentRecord = current
                    _state.update { it.copy(novel = SourceNovelReaderState(selected, false, document, anchor, units.getOrNull(index - 1),
                        units.getOrNull(index + 1), label, account, units, images, imageAnchor, offset != null || permille > 0,
                        history = SourceHistoryWrite.offline(account, current, privateSession), privateSession = privateSession, origin = origin), saveFailed = false) }
                } else {
                    val ids = session.manifest.pages.map { it.pageId }
                    val (page, fraction) = progress.imageResume(account.profileId, current.ref, current.unitId, ids)
                    requireOwner(account, mark); session.validate()
                    check(progress.isProgressCurrent(account.profileId, current.ref, origin))
                    chapterRecords = siblings; currentRecord = current
                    val reader = SourceImageReaderState(selected, false, pageIds = ids, page = page, fraction = fraction,
                        previous = units.getOrNull(index - 1), next = units.getOrNull(index + 1),
                        chapterLabel = label, account = account, chapters = units, chapterSource = session,
                        history = SourceHistoryWrite.offline(account, current, privateSession), privateSession = privateSession, origin = origin)
                    reader.strip = SourceImageStrip(reader, viewModelScope,
                        load = { next ->
                            val saved = siblings.single { it.unitId == next.unitId && it.ref.target == next.media.target }
                            offlineChapter(account, mark, saved, next, units, privateSession)
                        }, flush = ::flush, verify = { requireOwner(account, mark); check(state.value.reader === reader) })
                    _state.update { it.copy(reader = reader, saveFailed = false) }
                }
                opened = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (mark == stamp()) {
                availability[record] = false
                _state.update { it.copy(unavailable = it.unavailable + record.id, message = "This saved chapter could not be opened. It may be missing or damaged. Remove it and download it again from its source.") }
            } }
            finally { opened?.close(); if (mark == stamp()) _state.update { it.copy(busy = false) } }
        }
    }

    private suspend fun offlineChapter(account: AccountScope, mark: Pair<String?, Long>, saved: ReadingDownload,
        unit: SourceMediaUnit, units: List<SourceMediaUnit>, privateSession: Boolean): SourceImageReaderState {
        requireOwner(account, mark)
        val origin = progress.captureProgressOrigin(account)
        val current = requireNotNull(downloads.get(account, saved.id))
        check(current.withoutCleanupReceipt() == saved.withoutCleanupReceipt() && !(hideAdult.value && current.isAdult == true))
        val source = files.source(account, current) {
            requireOwner(account, mark)
            check(downloads.get(account, current.id)?.withoutCleanupReceipt() == current.withoutCleanupReceipt() && !(hideAdult.value && current.isAdult == true))
        }
        try {
            val index = units.indexOf(unit)
            check(index >= 0)
            val result = SourceImageReaderState(unit, false, pageIds = source.manifest.pages.map { it.pageId },
                previous = units.getOrNull(index - 1), next = units.getOrNull(index + 1),
                chapterLabel = "Saved chapter ${index + 1} of ${units.size}", account = account, chapters = units, chapterSource = source,
                history = SourceHistoryWrite.offline(account, current, privateSession), privateSession = privateSession, origin = origin)
            requireOwner(account, mark); source.validate()
            check(progress.isProgressCurrent(account.profileId, current.ref, origin))
            return result
        } catch (error: Throwable) { withContext(NonCancellable) { source.closeAndJoin() }; throw error }
    }

    fun chapter(unit: SourceMediaUnit, preview: Boolean) {
        if (!preview) chapterRecords.singleOrNull { it.unitId == unit.unitId && it.ref.target == unit.media.target }?.let(::open)
    }

    fun position(unit: SourceMediaUnit, page: Int, fraction: Double) {
        val root = state.value.reader ?: return
        val reader = if (root.unit === unit) root else root.strip?.snapshot?.value?.chapters?.singleOrNull { it.unit === unit } ?: return
        val account = reader.account ?: return
        if (state.value.busy || root.strip?.contains(reader) == false || page !in 0 until reader.pageCount || !fraction.isFinite() || fraction !in 0.0..1.0) return
        writer.position(ImageProgressMark(account.profileId, unit.media, unit.unitId, page, reader.pageCount, reader.pageIds[page], fraction, stamp(), account,
            privateSession = reader.privateSession || com.anilili.data.privacy.IncognitoMode.on, history = reader.history, origin = reader.origin))
    }
    fun novelPosition(unit: SourceMediaUnit, offset: Int, permille: Int, imageAnchor: String? = null) {
        val reader = state.value.novel ?: return
        val document = reader.document ?: return
        val account = reader.account ?: return
        if (state.value.busy || reader.unit !== unit || !document.hasContent) return
        if (imageAnchor != null && parseImageReadingAnchor(imageAnchor)?.first !in reader.images?.pageIds.orEmpty()) return
        novelWriter.position(NovelProgressMark(account.profileId, unit.media, unit.unitId, document.revision,
            offset.coerceIn(0, document.length), permille.coerceIn(0, 1000), stamp(), account, imageAnchor,
            privateSession = reader.privateSession || com.anilili.data.privacy.IncognitoMode.on, history = reader.history, origin = reader.origin))
    }
    private fun pendingSaves() = listOfNotNull(writer.flush(), novelWriter.flush())
    suspend fun flush() { pendingSaves().awaitAll() }
    fun back() {
        if (state.value.busy) return
        val mark = stamp(); _state.update { it.copy(busy = true) }
        operation = viewModelScope.launch {
            try { flush(); if (mark == stamp()) { operation = null; retireReader() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _state.update { it.copy(saveFailed = true, message = "Reading progress could not be saved. Retry or choose Leave without saving.") } }
            finally { if (mark == stamp()) _state.update { it.copy(busy = false) } }
        }
    }
    fun retrySave() {
        if (state.value.busy) return
        val mark = stamp()
        operation = viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try { flush(); if (mark == stamp()) _state.update { it.copy(saveFailed = false, message = null) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
            finally { if (mark == stamp()) _state.update { it.copy(busy = false) } }
        }
    }
    fun leaveUnsaved() { if (state.value.saveFailed && !state.value.busy) { epoch++; retireReader() } }
    fun show() { availability.clear(); visible.value = true }
    fun stop() { pendingSaves(); retireReader(); visible.value = false }
    override fun onCleared() { stop() }
}
