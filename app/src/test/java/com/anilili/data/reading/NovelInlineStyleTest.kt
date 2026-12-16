package com.anilili.data.reading

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.anilili.data.model.NovelInlineStyle
import com.anilili.data.model.validateNovelStyles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NovelInlineStyleTest {
    @Test fun stylingAndBlockSplittingKeepTheOriginalRevisionAndExactUtf16Anchors() = runBlocking<Unit> {
        val text = "Plain 📚 bold italic and more text.\n\nNext paragraph."
        val bold = text.indexOf("bold"); val italic = text.indexOf("italic")
        val styles = listOf(NovelInlineStyle(bold, bold + 4, bold = true), NovelInlineStyle(italic, italic + 6, italic = true))
        val document = novelDocument(text, styles)
        assertEquals(novelDocument(text).revision, document.revision)
        val split = document.withBlockUnits(8)
        assertEquals(styles, split.styles); assertEquals(text, split.blocks.joinToString("") { it.text })
        for (block in split.blocks) {
            val rendered = novelWordSpacing(block.text, 0.5, 1.0, split.styles, block.start)
            assertEquals(block.text, rendered.text)
            for (index in block.text.indices) {
                val expected = styles.singleOrNull { block.start + index in it.start until it.end }
                val spans = rendered.spanStyles.filter { index in it.start until it.end }
                assertEquals(expected?.bold == true, spans.any { it.item.fontWeight == FontWeight.Bold })
                assertEquals(expected?.italic == true, spans.any { it.item.fontStyle == FontStyle.Italic })
            }
        }
        val clipped = document.sliceBlocks(bold + 1, italic + 2)
        assertEquals(text.substring(bold + 1, italic + 2), clipped.joinToString("") { it.text })
        val rendered = novelWordSpacing(clipped.first().text, 0.0, 0.0, styles, clipped.first().start)
        assertTrue(rendered.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 })
    }

    @Test fun invalidRangesCannotEscapeTheTextOrSplitUnicodePairs() {
        val text = "A📚B"
        val invalid = listOf(listOf(NovelInlineStyle(1, 2, bold = true)), listOf(NovelInlineStyle(2, 3, italic = true)),
            listOf(NovelInlineStyle(0, 5, bold = true)), listOf(NovelInlineStyle(0, 3, bold = true), NovelInlineStyle(1, 3, italic = true)))
        for (styles in invalid) {
            try { validateNovelStyles(text, styles); fail("Invalid style range accepted") } catch (_: IllegalArgumentException) { }
        }
        validateNovelStyles(text, listOf(NovelInlineStyle(1, 3, bold = true)))
    }
}
