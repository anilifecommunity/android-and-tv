package com.anilili.ui.sources

import android.app.Application
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.anilili.data.reading.*
import com.anilili.data.model.NovelInlineStyle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelPageLayoutTest {
    private fun measurer() = TextMeasurer(createFontFamilyResolver(RuntimeEnvironment.getApplication()), Density(1f), LayoutDirection.Ltr, 0)
    private val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 19.6.sp)

    @Test fun illustratedPagesUseTheSameMeasuredTextAndKeepImagesOutsideTypography() = runBlocking {
        val text = "Bold text with spaces. ".repeat(15)
        val images = listOf(NovelIllustration(0, "image-sha256-" + "a".repeat(64), "cover"),
            NovelIllustration(23, "image-sha256-" + "b".repeat(64), "inside"), NovelIllustration(text.length, null, "unavailable"))
        val document = novelDocument(text, listOf(NovelInlineStyle(0, text.length, bold = true)), images)
        val measurer = measurer()
        val pages = layoutNovelPages(document, measurer, style, 180, 200, 8, 0.0, 1.0)
        assertEquals(images, pages.illustrations.values.toList())
        assertEquals(text, (0 until pages.size).joinToString("") { text.substring(pages.start(it), pages.end(it)) })
        for (page in 0 until pages.size) {
            if (page in pages.illustrations) { assertEquals(pages.start(page), pages.end(page)); continue }
            val height = document.sliceBlocks(pages.start(page), pages.end(page)).filter { it.illustration == null }.sumOf { block ->
                measurer.measure(novelWordSpacing(block.text, 0.0, 1.0, document.styles, block.start), style,
                    constraints = Constraints(maxWidth = 180), skipCache = true).size.height + if (block.paragraphEnd) 8 else 0
            }
            assertTrue("Mixed page $page exceeds the viewport", height <= 200)
        }
    }

    @Test fun measuredPagesFitTheirActualTypographyAndParagraphGaps() = runBlocking {
        val text = (0..99).joinToString("\n\n") { "Sentence $it has quite a few words so the page fills up." }
        val document = novelDocument(text)
        val measurer = measurer()
        val pages = layoutNovelPages(document, measurer, style, 180, 200, 8, 0.0, 2.0)
        assertTrue(pages.size > 1)
        assertEquals(text, (0 until pages.size).joinToString("") { text.substring(pages.start(it), pages.end(it)) })
        for (page in 0 until pages.size) {
            var height = 0
            for (block in document.sliceBlocks(pages.start(page), pages.end(page))) {
                height += measurer.measure(novelWordSpacing(block.text, 0.0, 2.0), style,
                    constraints = Constraints(maxWidth = 180), skipCache = true).size.height
                if (block.paragraphEnd) height += 8
            }
            assertTrue("Page $page exceeds its measured viewport", height <= 200)
        }
    }

    @Test fun aShortChapterFitsOnePageAndCharacterAnchorsSurviveReflow() = runBlocking {
        val document = novelDocument("Just a short line.")
        val measurer = measurer()
        val wide = layoutNovelPages(document, measurer, style, 1000, 1000, 8, 0.0, 0.0)
        assertEquals(1, wide.size); assertEquals(document.length, wide.end(0))
        val text = "A sentence with words. ".repeat(60)
        val longer = novelDocument(text)
        val small = layoutNovelPages(longer, measurer, style, 160, 180, 8, 0.0, 0.0)
        val large = layoutNovelPages(longer, measurer, style.copy(fontSize = 24.sp, lineHeight = 30.sp), 220, 220, 8, 0.0, 0.0)
        val anchor = small.start(minOf(3, small.size - 1)) + 2
        val target = large.pageAt(anchor)
        assertTrue(anchor in large.start(target) until large.end(target))
    }

    @Test fun formattedPagesFitTheSameInlineTypographyThatTheReaderPaints() = runBlocking {
        val text = "Wide bold headings change how many words fit on each line. ".repeat(60)
        val document = novelDocument(text, listOf(NovelInlineStyle(0, text.length, bold = true)))
        val measurer = measurer(); val proportional = style.copy(fontFamily = FontFamily.Default)
        val pages = layoutNovelPages(document, measurer, proportional, 180, 180, 0, 0.0, 1.0)
        assertTrue(pages.size > 1)
        assertEquals(text, (0 until pages.size).joinToString("") { text.substring(pages.start(it), pages.end(it)) })
        for (page in 0 until pages.size) {
            val height = document.sliceBlocks(pages.start(page), pages.end(page)).sumOf { block ->
                measurer.measure(novelWordSpacing(block.text, 0.0, 1.0, document.styles, block.start), proportional,
                    constraints = Constraints(maxWidth = 180), skipCache = true).size.height
            }
            assertTrue("Formatted page $page exceeds the viewport", height <= 180)
        }
    }
}
