package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import kotlin.math.roundToInt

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

internal fun novelDocument(text: String): NovelDocument {
    require(text.length <= 4 * 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(text))
    val blocks = buildList {
        var start = 0
        while (start < text.length) {
            // Bound even a source's single enormous paragraph; keep UTF-16 pairs and all whitespace.
            var end = minOf(start + 2048, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            for (index in end - 1 downTo start + 512) {
                if (text[index] == '\n') { end = index + 1; break }
            }
            add(NovelTextBlock(start, text.substring(start, end)))
            start = end
        }
    }
    return NovelDocument(blocks, text.length, "text-sha256-" + extensionSha256(text.toByteArray(Charsets.UTF_8)), text.any { !it.isWhitespace() })
}
