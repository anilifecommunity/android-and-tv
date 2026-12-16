package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.reading.sourceStripPageIds
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SourceStripPage(val reader: SourceImageReaderState, val page: Int, val key: String)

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
    private val _preparing = MutableStateFlow(false)
    val preparing = _preparing.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed = _failed.asStateFlow()
    private var work: Job? = null
    private var visibleKey = snapshot.value.pages[root.page].key
    private var progressOwner = root
    private val boundary = Mutex()

    fun contains(reader: SourceImageReaderState) = !closed.get() && snapshot.value.chapters.any { it === reader }
    fun visible(page: SourceStripPage) { if (contains(page.reader)) visibleKey = page.key }

    fun prepare(page: SourceStripPage, retry: Boolean = false) {
        val before = snapshot.value
        if (closed.get() || work?.isActive == true || (_failed.value && !retry) || page.reader !== before.chapters.last() ||
            page.page < page.reader.pageCount - 2) return
        if (before.chapters.size == 3 && before.pages.any { it.key == visibleKey && it.reader === before.chapters.first() }) return
        val next = page.reader.next?.takeIf { it.unavailable == null } ?: return
        if (before.chapters.any { it.unit.ref == next.ref }) return
        _failed.value = false; _preparing.value = true
        work = scope.launch {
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
                _preparing.value = false
            }
        }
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
            work?.cancel()
            snapshot.value.chapters.forEach { it.closeResources() }
        }
    }
    suspend fun closeAndJoin() {
        close()
        withContext(NonCancellable) {
            work?.join()
            snapshot.value.chapters.forEach { it.closeResourcesAndJoin() }
        }
    }
}
