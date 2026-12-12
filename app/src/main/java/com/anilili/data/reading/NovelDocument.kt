package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.extensions.SourceChapterText
import com.anilili.data.model.NovelInlineStyle
import com.anilili.data.model.validateNovelStyles
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable

@Serializable
internal data class NovelIllustration(val offset: Int, val pageId: String?, val alt: String) {
    init {
        require(offset in 0..4 * 1024 * 1024 && (pageId == null || IMAGE_PAGE_ID.matches(pageId)))
        require(alt.codePointCount(0, alt.length) <= 512 && Charsets.UTF_8.newEncoder().canEncode(alt))
    }
    override fun toString() = "NovelIllustration"
}

internal class NovelTextBlock(val start: Int, val text: String, val paragraphEnd: Boolean = text.endsWith("\n\n"),
    val illustration: NovelIllustration? = null) {
    override fun toString() = "NovelTextBlock"
}

/** Lazy native text layout; markup has already crossed the source's typed text/style boundary. */
internal class NovelDocument(val blocks: List<NovelTextBlock>, val length: Int, val revision: String, val hasContent: Boolean,
    val styles: List<NovelInlineStyle> = emptyList()) {
    val illustrations = blocks.mapNotNull { it.illustration }
    override fun toString() = "NovelDocument"

    fun blockAt(offset: Int, preferText: Boolean = false): Int? {
        if (blocks.isEmpty()) return null
        val target = offset.coerceIn(0, length)
        var low = 0; var high = blocks.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (blocks[middle].start < target) low = middle + 1 else high = middle
        }
        if (preferText) {
            var index = low
            while (index < blocks.size && blocks[index].start == target) {
                if (blocks[index].illustration == null) return index
                index++
            }
        }
        return (if (low < blocks.size && blocks[low].start == target) low else low - 1).coerceIn(blocks.indices)
    }

    fun permille(offset: Int, atEnd: Boolean, pageId: String? = null, fraction: Double = 0.0): Int {
        require(fraction.isFinite() && fraction in 0.0..1.0)
        if (!hasContent) return 0
        if (atEnd) return 1000
        val image = pageId?.let { id -> illustrations.indexOfFirst { it.pageId == id }.also { require(it >= 0) } }
        if (image == null && length == 0) return 0
        val position = if (image != null) illustrations[image].offset + image + fraction
            else offset.coerceIn(0, length).toDouble() + illustrations.count { it.offset <= offset }
        return (position / (length + illustrations.size) * 1000).roundToInt().coerceIn(0, 1000)
    }

    /** Image-only chapters have no text offset to restore from another device. */
    fun imageAnchorAt(permille: Int): String? {
        if (length != 0 || illustrations.isEmpty()) return null
        val position = permille.coerceIn(0, 1000) / 1000.0 * illustrations.size
        val index = position.toInt().coerceIn(illustrations.indices)
        val pageId = illustrations[index].pageId ?: return null
        return imageReadingAnchor(pageId, (position - index).coerceIn(0.0, 1.0))
    }
}

private fun novelTextBlocks(text: String, maximum: Int, base: Int = 0): List<NovelTextBlock> {
    return buildList {
        var start = 0
        while (start < text.length) {
            // Bound even a source's single enormous paragraph; keep UTF-16 pairs and all whitespace.
            var end = minOf(start + maximum, text.length)
            var paragraphEnd: Int? = null
            for (index in start until end - 1) {
                if (text[index] == '\n' && text[index + 1] == '\n') { paragraphEnd = index + 2; break }
            }
            if (paragraphEnd != null) end = paragraphEnd else {
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                if (end < text.length && end > start + 1 && text[end - 1] == '\n' && text[end] == '\n') end--
                for (index in end - 1 downTo start + maximum / 4) {
                    if (text[index] == '\n') { end = index + 1; break }
                }
            }
            add(NovelTextBlock(base + start, text.substring(start, end)))
            start = end
        }
    }
}

internal fun NovelDocument.sliceBlocks(start: Int, end: Int): List<NovelTextBlock> {
    require(start in 0..length && end in start..length)
    if (start == end) return emptyList()
    return buildList {
        var index = requireNotNull(blockAt(start))
        while (index < blocks.size && blocks[index].start < end) {
            val block = blocks[index++]
            val from = maxOf(0, start - block.start)
            val to = minOf(block.text.length, end - block.start)
            add(if (from == 0 && to == block.text.length) block else
                NovelTextBlock(block.start + from, block.text.substring(from, to), block.paragraphEnd && to == block.text.length))
        }
    }
}

internal suspend fun NovelDocument.withBlockUnits(maximum: Int): NovelDocument = withContext(Dispatchers.Default) {
    require(maximum in 2..2048)
    if (blocks.all { it.text.length <= maximum }) return@withContext this@withBlockUnits
    val shorter = buildList {
        for (block in blocks) {
            currentCoroutineContext().ensureActive()
            if (block.illustration != null) add(block) else addAll(novelTextBlocks(block.text, maximum, block.start))
        }
    }
    NovelDocument(shorter, length, revision, hasContent, styles)
}

internal fun novelDocument(text: String, styles: List<NovelInlineStyle> = emptyList(), illustrations: List<NovelIllustration> = emptyList()): NovelDocument {
    require(text.length <= 4 * 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(text))
    validateNovelStyles(text, styles)
    validateNovelIllustrations(text, illustrations)
    val blocks = buildList {
        var offset = 0
        for (image in illustrations) {
            addAll(novelTextBlocks(text.substring(offset, image.offset), 2048, offset))
            add(NovelTextBlock(image.offset, "", paragraphEnd = false, illustration = image))
            offset = image.offset
        }
        addAll(novelTextBlocks(text.substring(offset), 2048, offset))
    }
    return NovelDocument(blocks, text.length, "text-sha256-" + extensionSha256(text.toByteArray(Charsets.UTF_8)),
        text.any { !it.isWhitespace() } || illustrations.isNotEmpty(), styles)
}

internal fun validateNovelIllustrations(text: String, illustrations: List<NovelIllustration>) {
    require(illustrations.size <= 2000 && illustrations.zipWithNext().all { (left, right) -> left.offset <= right.offset })
    require(illustrations.all { it.offset in 0..text.length && (it.offset == text.length || !text[it.offset].isLowSurrogate()) })
    val ids = illustrations.mapNotNull { it.pageId }
    require(ids.distinct().size == ids.size)
}

internal fun novelDocument(chapter: SourceChapterText): NovelDocument = novelDocument(chapter.text, chapter.styles, novelIllustrations(chapter))

internal fun novelIllustrations(chapter: SourceChapterText): List<NovelIllustration> {
    val ids = sourcePageIds(chapter.illustrations.mapNotNull { it.image })
    var index = 0
    return chapter.illustrations.map {
        NovelIllustration(it.offset, if (it.image != null) ids[index++] else null, it.alt)
    }
}
