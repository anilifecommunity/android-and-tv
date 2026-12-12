package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.model.NovelInlineStyle
import com.anilili.data.model.validateNovelStyles
import kotlin.math.roundToInt
import kotlinx.coroutines.*

internal class NovelTextBlock(val start: Int, val text: String, val paragraphEnd: Boolean = text.endsWith("\n\n")) {
    override fun toString() = "NovelTextBlock"
}

/** Lazy native text layout; markup has already crossed the source's typed text/style boundary. */
internal class NovelDocument(val blocks: List<NovelTextBlock>, val length: Int, val revision: String, val hasContent: Boolean,
    val styles: List<NovelInlineStyle> = emptyList()) {
    override fun toString() = "NovelDocument"

    fun blockAt(offset: Int): Int? {
        if (blocks.isEmpty()) return null
        val found = blocks.binarySearchBy(offset.coerceIn(0, length)) { it.start }
        return (if (found >= 0) found else -found - 2).coerceIn(blocks.indices)
    }

    fun permille(offset: Int, atEnd: Boolean): Int = when {
        !hasContent -> 0
        atEnd -> 1000
        else -> (offset.coerceIn(0, length).toDouble() / length * 1000).roundToInt()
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
            addAll(novelTextBlocks(block.text, maximum, block.start))
        }
    }
    NovelDocument(shorter, length, revision, hasContent, styles)
}

internal fun novelDocument(text: String, styles: List<NovelInlineStyle> = emptyList()): NovelDocument {
    require(text.length <= 4 * 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(text))
    validateNovelStyles(text, styles)
    val blocks = novelTextBlocks(text, 2048)
    return NovelDocument(blocks, text.length, "text-sha256-" + extensionSha256(text.toByteArray(Charsets.UTF_8)), text.any { !it.isWhitespace() }, styles)
}
