package com.anilili.ui.sources

import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import com.anilili.data.reading.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun layoutNovelPages(document: NovelDocument, measurer: TextMeasurer, style: TextStyle,
    width: Int, height: Int, paragraphPixels: Int, letter: Double, word: Double): NovelPagination {
    require(width > 0 && height > 0 && paragraphPixels >= 0)
    val text = document.blocks.joinToString("") { it.text }
    check(text.length == document.length)
    return paginateNovelText(text) { start, end ->
        var used = 0L
        for (block in document.sliceBlocks(start, end)) {
            currentCoroutineContext().ensureActive()
            val styled = novelWordSpacing(block.text, letter, word, document.styles, block.start)
            used += measurer.measure(styled, style, constraints = Constraints(maxWidth = width), skipCache = true).size.height
            if (block.paragraphEnd) used += paragraphPixels
            if (used > height) return@paginateNovelText false
        }
        true
    }
}
