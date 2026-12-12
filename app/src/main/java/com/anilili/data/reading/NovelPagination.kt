package com.anilili.data.reading

import kotlinx.coroutines.*

internal class NovelPagination(private val ends: IntArray, val illustrations: Map<Int, NovelIllustration> = emptyMap()) {
    val size: Int get() = ends.size
    fun start(page: Int): Int = if (page == 0) 0 else ends[page - 1]
    fun end(page: Int): Int = ends[page]
    fun pageAt(offset: Int): Int {
        val target = offset.coerceIn(0, ends.last())
        var low = 0; var high = ends.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (ends[middle] <= target) low = middle + 1 else high = middle
        }
        return low.coerceAtMost(ends.lastIndex)
    }
    fun restoredPage(offset: Int, imageAnchor: String?, hasSavedPosition: Boolean): Int {
        val id = parseImageReadingAnchor(imageAnchor)?.first
        return illustrations.entries.firstOrNull { id != null && it.value.pageId == id }?.key
            ?: if (hasSavedPosition) pageAt(offset) else 0
    }
    override fun toString() = "NovelPagination"
}

internal suspend fun paginateNovelDocument(document: NovelDocument, fits: suspend (Int, Int) -> Boolean): NovelPagination {
    val text = document.blocks.joinToString("") { it.text }
    check(text.length == document.length)
    if (document.illustrations.isEmpty()) return paginateNovelText(text, fits)
    var ends = IntArray(128)
    var count = 0
    val images = mutableMapOf<Int, NovelIllustration>()
    fun append(end: Int) {
        check(count < 131_072) { "Chapter needs a smaller font or scrolling" }
        if (count == ends.size) ends = ends.copyOf(minOf(131_072, ends.size * 2))
        ends[count++] = end
    }
    suspend fun appendText(start: Int, end: Int) {
        if (start == end) return
        val pages = paginateNovelText(text.substring(start, end)) { from, to -> fits(start + from, start + to) }
        for (page in 0 until pages.size) append(start + pages.end(page))
    }
    var start = 0
    for (image in document.illustrations) {
        currentCoroutineContext().ensureActive()
        appendText(start, image.offset)
        images[count] = image
        append(image.offset)
        start = image.offset
    }
    appendText(start, text.length)
    return NovelPagination(ends.copyOf(count), images)
}

/** Native range adaptation of the pinned styled-span paginator; the measurer owns the styles. */
internal suspend fun paginateNovelText(text: String, fits: suspend (Int, Int) -> Boolean): NovelPagination = withContext(Dispatchers.Default) {
    require(text.length <= 4 * 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(text))
    if (text.isEmpty()) return@withContext NovelPagination(intArrayOf(0))
    // shortcut: measure at most 65536 UTF16 units, use streamed line metrics if compact chapters need fuller pages.
    val maximumSlice = 65_536
    // shortcut: index at most 131072 pages, use a disk index if real chapters exceed this bound.
    val maximumPages = 131_072
    var ends = IntArray(128)
    var count = 0
    var start = 0
    fun safeEnd(end: Int): Int = if (end < text.length && end > 0 && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end - 1 else end
    suspend fun measured(end: Int): Boolean { currentCoroutineContext().ensureActive(); return fits(start, end) }
    while (start < text.length) {
        currentCoroutineContext().ensureActive()
        check(count < maximumPages) { "Chapter needs a smaller font or scrolling" }
        val first = start + if (text[start].isHighSurrogate()) 2 else 1
        check(measured(first)) { "The page cannot fit a character" }
        val limit = safeEnd(minOf(text.length, start + maximumSlice))
        var best = first
        var high = limit
        var probe = safeEnd(minOf(limit, start + 128))
        while (probe > best) {
            if (!measured(probe)) { high = probe; break }
            best = probe
            if (probe == limit) break
            probe = safeEnd(minOf(limit, start + (probe - start) * 2))
        }
        var low = best + 1
        while (low < high) {
            val mid = low + (high - low) / 2
            val candidate = safeEnd(mid)
            if (candidate > start && measured(candidate)) { best = maxOf(best, candidate); low = mid + 1 }
            else high = mid
        }
        var end = best
        if (best != text.length) {
            for (index in best - 1 downTo start) {
                if (text[index] == ' ' || text[index] == '\n' || text[index] == '\t') { end = index + 1; break }
            }
        }
        if (count == ends.size) ends = ends.copyOf(minOf(maximumPages, ends.size * 2))
        ends[count++] = end
        start = end
    }
    NovelPagination(ends.copyOf(count))
}
