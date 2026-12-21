package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.reading.sourceStripPageIds
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SourceStripPage(val reader: SourceImageReaderState, val page: Int, val key: String)

/** A transient viewport handoff, independent of the page used to record chapter completion. */
internal class SourceImageCursor(val reader: SourceImageReaderState, val page: Int, val fraction: Double) {
    val pageId: String
    init {
        require(page in 0 until reader.pageCount && fraction.isFinite() && fraction in 0.0..1.0)
        pageId = reader.pageIds[page]
        require(pageId.isNotEmpty() && reader.pageIds.indexOf(pageId) == page && reader.pageIds.lastIndexOf(pageId) == page)
    }
    fun belongsTo(root: SourceImageReaderState) = root.strip?.contains(reader) ?: (reader === root)
    fun resolve(ids: List<String>): Pair<Int, Double> {
        val index = ids.indexOf(pageId)
        check(index >= 0 && ids.lastIndexOf(pageId) == index) { "The visible page changed before the layout transition" }
        return index to fraction
    }
    override fun toString() = "SourceImageCursor"
}

internal class SourceStripSnapshot(chapters: List<SourceImageReaderState>) {
    val chapters = chapters.toList()
    val pages: List<SourceStripPage>
    init {
        require(chapters.size in 1..3 && chapters.map { it.unit.ref }.distinct().size == chapters.size)
        val first = chapters.first()
        require(chapters.all { it.unit.profileId == first.unit.profileId && it.unit.media.target == first.unit.media.target &&
            it.unit.configurationSha256 == first.unit.configurationSha256 && it.account == first.account && it.preview == first.preview })
        pages = chapters.flatMap { chapter -> sourceStripPageIds(chapter.unit, chapter.pageIds).mapIndexed { index, key -> SourceStripPage(chapter, index, key) } }
        require(pages.size <= 6000 && pages.map { it.key }.distinct().size == pages.size)
    }

    /** The cursor belongs to an exact chapter, not an index in a changing three-chapter window. */
    fun startAt(reader: SourceImageReaderState, page: Int, fraction: Double): Pair<Int, Double> {
        require(page in 0 until reader.pageCount && fraction.isFinite() && fraction in 0.0..1.0)
        val index = pages.indexOfFirst { it.reader === reader && it.page == page }
        check(index >= 0) { "Reader chapter has left the strip window" }
        return index to fraction
    }
}

/** One stable reading session owns a bounded chapter window and flushes before changing progress owner. */
internal class SourceImageStrip(root: SourceImageReaderState, private val scope: CoroutineScope,
    private val load: suspend (SourceMediaUnit) -> SourceImageReaderState,
    private val flush: suspend () -> Unit, private val verify: suspend () -> Unit) {
    private val closed = AtomicBoolean(false)
    private val _snapshot = MutableStateFlow(SourceStripSnapshot(listOf(root)))
    val snapshot = _snapshot.asStateFlow()
    private val _active = MutableStateFlow(root)
    val active = _active.asStateFlow()
    private val _viewport = MutableStateFlow(SourceImageCursor(root, root.page, root.fraction))
    val viewport: SourceImageCursor get() = _viewport.value
    private val _preparing = MutableStateFlow(false)
    val preparing = _preparing.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed = _failed.asStateFlow()
    private val workLock = Any()
    private var work: Job? = null
    @Volatile private var visibleKey = snapshot.value.pages[root.page].key
    private var progressOwner = root
    private val boundary = Mutex()

    fun contains(reader: SourceImageReaderState) = !closed.get() && snapshot.value.chapters.any { it === reader }
    fun rememberViewport(reader: SourceImageReaderState, page: Int, fraction: Double) {
        if (!contains(reader)) return
        val old = viewport
        if (old.reader !== reader || old.page != page || old.fraction != fraction)
            _viewport.value = SourceImageCursor(reader, page, fraction)
    }
    fun visible(page: SourceStripPage, fraction: Double = 0.0) {
        if (contains(page.reader)) {
            rememberViewport(page.reader, page.page, fraction)
            visibleKey = page.key
        }
    }

    fun prepare(page: SourceStripPage, retry: Boolean = false) {
        val admitted = synchronized(workLock) { admitPreparation(page, retry) }
        admitted?.start()
    }

    /** Called with workLock held; no loading or resource cleanup runs under that lock. */
    private fun admitPreparation(page: SourceStripPage, retry: Boolean): Job? {
        val before = snapshot.value
        if (closed.get() || work?.isCompleted == false || (_failed.value && !retry) || page.reader !== before.chapters.last() ||
            page.page < page.reader.pageCount - 2) return null
        if (before.chapters.size == 3 && before.pages.any { it.key == visibleKey && it.reader === before.chapters.first() }) return null
        val next = page.reader.next?.takeIf { it.unavailable == null } ?: return null
        if (before.chapters.any { it.unit.ref == next.ref }) return null
        val nextWork = scope.launch(start = CoroutineStart.LAZY) {
            var opened: SourceImageReaderState? = null
            try {
                verify()
                val chapter = load(next)
                opened = chapter
                currentCoroutineContext().ensureActive(); verify()
                check(!closed.get() && snapshot.value === before && chapter.unit === next)
                val firstVisible = before.chapters.indexOfFirst { chapter -> before.pages.any { it.key == visibleKey && it.reader === chapter } }
                if (before.chapters.size == 3 && firstVisible <= 0) return@launch
                val retained = if (before.chapters.size == 3) before.chapters.drop(1) else before.chapters
                val after = SourceStripSnapshot(retained + chapter)
                _snapshot.value = after
                opened = null
                if (before.chapters.size == 3) before.chapters.first().closeResourcesAndJoin()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (!closed.get()) _failed.value = true }
            finally {
                withContext(NonCancellable) { opened?.closeResourcesAndJoin() }
            }
        }
        work = nextWork
        _failed.value = false; _preparing.value = true
        nextWork.invokeOnCompletion {
            synchronized(workLock) { if (work === nextWork) _preparing.value = false }
        }
        return nextWork
    }

    suspend fun follow(position: SourceStripPage, displayed: SourceStripPage): Boolean = boundary.withLock {
        if (!contains(position.reader) || !contains(displayed.reader)) return@withLock false
        require(position.page in 0 until position.reader.pageCount && displayed.page in 0 until displayed.reader.pageCount)
        if (progressOwner !== position.reader) flush()
        verify(); position.reader.verifyPage(position.page)
        if (!contains(position.reader) || !contains(displayed.reader)) return@withLock false
        progressOwner = position.reader
        _active.value = displayed.reader
        true
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            synchronized(workLock) { work }?.cancel()
            snapshot.value.chapters.forEach { it.closeResources() }
        }
    }
    suspend fun closeAndJoin() {
        close()
        withContext(NonCancellable) {
            synchronized(workLock) { work }?.join()
            snapshot.value.chapters.forEach { it.closeResourcesAndJoin() }
        }
    }
}
