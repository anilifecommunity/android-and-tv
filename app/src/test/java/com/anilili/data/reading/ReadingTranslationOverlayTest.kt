package com.anilili.data.reading

import android.app.Application
import android.graphics.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReadingTranslationOverlayTest {
    private fun region(text: String, left: Double = .25, top: Double = .45, right: Double = .35, bottom: Double = .5) =
        ReadingTranslatedRegion("original", text, ReadingTextBounds(left, top, right, bottom))

    @Test fun authoritativeViewportHandlesLetterboxCropPanAndHiddenOrInvalidBounds() {
        val letterbox = SourceTileViewport(200, 100, 100, 100, .5)
        assertEquals(RectF(25f, 35f, 75f, 65f), readingOverlayBounds(RectF(50f, 20f, 150f, 80f), letterbox))
        val crop = SourceTileViewport(300, 900, 100, 100, 1.0, 80.0, 200.0, SourceContentRect(50, 100, 250, 600))
        assertEquals(RectF(0f, 0f, 40f, 50f), readingOverlayBounds(RectF(20f, 150f, 120f, 250f), crop))
        assertNull(readingOverlayBounds(RectF(0f, 0f, 1f, 1f), crop))
        assertNull(readingOverlayBounds(RectF(Float.NaN, 0f, 1f, 1f), crop))
        assertNull(readingOverlayBounds(RectF(1f, 0f, 1f, 1f), crop))
    }

    @Test fun adjacentTallBandsShareOneSourceRegionAndClipItsExactRows() {
        val bounds = RectF(20f, 50950f, 80f, 51050f)
        val first = SourceTileViewport(1000, 100000, 1000, 1000, 1.0, content = SourceContentRect(0, 50000, 1000, 51000))
        val second = SourceTileViewport(1000, 100000, 1000, 1000, 1.0, content = SourceContentRect(0, 51000, 1000, 52000))
        assertEquals(RectF(20f, 950f, 80f, 1000f), readingOverlayBounds(bounds, first))
        assertEquals(RectF(20f, 0f, 80f, 50f), readingOverlayBounds(bounds, second))
    }

    @Test fun paragraphsWrapBeyondNarrowGlyphAnchorsButStayInsideThePage() = runBlocking<Unit> {
        val text = "डेनजी, हमें मिल गया है एक और शैतान।"
        val result = ReadingPageTranslationResult(100, 100, listOf(region(text)))
        val overlay = withContext(Dispatchers.Default) { ReadingTranslationOverlay.build(result, 143f) }
        val bubble = overlay.bubbles.single()
        assertTrue(bubble.bounds.width() > 2048 * .1)
        assertTrue(bubble.text.lineCount > 1)
        assertEquals(text, bubble.text.text.toString())
        assertTrue(bubble.bounds.left >= 0 && bubble.bounds.top >= 0 && bubble.bounds.right <= 2048 && bubble.bounds.bottom <= 2048)
    }

    @Test fun expandedBubblesAvoidOtherGlyphAnchorsAndAlreadyPlacedTranslations() = runBlocking<Unit> {
        val result = ReadingPageTranslationResult(100, 100, listOf(
            region("पहला अनुवादित वाक्य काफी लंबा है और अगली बात तक जाता है।", .15, .45, .25, .5),
            region("दूसरा अनुवाद भी लंबा है और पहले वाक्य के पास ही है।", .35, .45, .45, .5)))
        val overlay = ReadingTranslationOverlay.build(result, 143f)
        val a = overlay.bubbles[0].bounds; val b = overlay.bubbles[1].bounds
        assertFalse(RectF.intersects(a, b))
        assertFalse(RectF.intersects(a, RectF(.35f * 2048, .45f * 2048, .45f * 2048, .5f * 2048)))
        assertFalse(RectF.intersects(b, RectF(.15f * 2048, .45f * 2048, .25f * 2048, .5f * 2048)))
    }

    @Test fun largeTypeRetainsFullTextAndNativePaintingCannotEscapeTheViewportOrReplaceDimensions() = runBlocking<Unit> {
        val text = "This is the full translation announced to the reader"
        val result = ReadingPageTranslationResult(100, 100, listOf(region(text, .2, .2, .8, .8)))
        val overlay = ReadingTranslationOverlay.build(result, 573f, textColor = Color.BLACK, backgroundColor = Color.RED)
        assertEquals(text, overlay.bubbles.single().text.text.toString())
        val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            val canvas = Canvas(bitmap)
            overlay.draw(canvas, SourceTileViewport(100, 100, 100, 100, 1.0))
            assertEquals(Color.BLUE, bitmap.getPixel(150, 150))
            assertTrue((0 until 100).any { y -> (0 until 100).any { x -> bitmap.getPixel(x, y) == Color.RED } })
            bitmap.eraseColor(Color.BLUE)
            overlay.draw(canvas, SourceTileViewport(200, 100, 100, 100, .5))
            assertEquals(Color.BLUE, bitmap.getPixel(50, 50))
        } finally { bitmap.recycle() }
    }
}
