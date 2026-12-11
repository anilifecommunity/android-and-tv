package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import kotlin.math.roundToInt
import kotlinx.coroutines.*

internal class NovelTextBlock(val start: Int, val text: String) {
    override fun toString() = "NovelTextBlock"
}

/** Lazy native text layout; chapter markup has already crossed the source's plain-text boundary. */
internal class NovelDocument(val blocks: List<NovelTextBlock>, val length: Int, val revision: String, val hasContent: Boolean) {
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
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            for (index in end - 1 downTo start + maximum / 4) {
                if (text[index] == '\n') { end = index + 1; break }
            }
            add(NovelTextBlock(base + start, text.substring(start, end)))
            start = end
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
    NovelDocument(shorter, length, revision, hasContent)
}

internal fun novelDocument(text: String): NovelDocument {
    require(text.length <= 4 * 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(text))
    val blocks = novelTextBlocks(text, 2048)
    return NovelDocument(blocks, text.length, "text-sha256-" + extensionSha256(text.toByteArray(Charsets.UTF_8)), text.any { !it.isWhitespace() })
}
