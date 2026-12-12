package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

/** Native equivalents of the pinned predecessor tile-pyramid tests, including exact edge cases. */
class SourceTilePyramidTest {
    private val tall = SourceTilePyramid(1080, 6000)
    private fun SourceTilePyramid.whole(sample: Int = 1) = tilesFor(0.0, 0.0, imageWidth.toDouble(), imageHeight.toDouble(), sample)

    @Test fun readablePreviewsRemainBoundedForVeryLongPages() {
        assertTrue(tall.baseTile.sample < tall.maxSample)
        assertTrue((1080 + tall.baseTile.sample - 1) / tall.baseTile.sample >= 256)
        assertEquals(SourceTileBounds(0, 0, 1080, 6000, tall.baseTile.sample), tall.baseTile)
        assertEquals(1, tall.whole(tall.maxSample).size)
        assertTrue(6000.0 / tall.maxSample <= 512 && 1080.0 / tall.maxSample <= 512)
        for (height in listOf(6000, 20_000, 100_000, 1_000_000)) {
            val page = SourceTilePyramid(1080, height)
            val sample = page.baseTile.sample
            val width = (1080L + sample - 1) / sample; val decodedHeight = (height.toLong() + sample - 1) / sample
            assertTrue(width * decodedHeight * 4 <= 2 * 1024 * 1024)
            assertTrue(width <= 512 && decodedHeight <= 4096)
            assertEquals(1, page.whole(page.maxSample).size)
        }
        val long = SourceTilePyramid(1080, 20_000)
        assertTrue((1080 + long.baseTile.sample - 1) / long.baseTile.sample >= 128)
    }

    @Test fun zoomLevelsRetainFullDetailAndCoarseFallback() {
        for (scale in listOf(1.0, 4.0)) assertEquals(1, tall.sampleFor(scale))
        assertEquals(2, tall.sampleFor(0.5)); assertEquals(4, tall.sampleFor(0.25)); assertEquals(8, tall.sampleFor(0.1))
        for (scale in listOf(0.0, -1.0)) assertEquals(tall.maxSample, tall.sampleFor(scale))
    }

    @Test fun viewportTilesCoverTheirPageWithoutGapsOrOverlap() {
        val visible = tall.tilesFor(0.0, 2400.0, 1080.0, 4800.0, 1)
        val whole = tall.whole()
        assertTrue(visible.isNotEmpty() && visible.size < whole.size)
        assertTrue(visible.all { it.left < 1080 && it.right > 0 && it.top < 4800 && it.bottom > 2400 })
        assertEquals(1080L * 6000, whole.sumOf { (it.right - it.left).toLong() * (it.bottom - it.top) })
        assertTrue(whole.all { it.right <= 1080 && it.bottom <= 6000 })
        whole.forEachIndexed { i, first -> whole.drop(i + 1).forEach { second ->
            assertFalse(first.left < second.right && second.left < first.right && first.top < second.bottom && second.top < first.bottom)
        } }
        assertTrue(tall.tilesFor(0.0, 9000.0, 1080.0, 9100.0, 1).isEmpty())
        assertTrue(tall.tilesFor(0.0, 0.0, 0.0, 0.0, 1).isEmpty())
    }

    @Test fun exactBoundariesAndValueKeysDoNotOverfetch() {
        assertEquals(1, SourceTilePyramid(300, 200).whole().size)
        assertEquals(1, SourceTilePyramid(512, 512).maxSample)
        assertEquals(2, SourceTilePyramid(1024, 1024).maxSample)
        val boundary = SourceTilePyramid(1024, 2048).tilesFor(0.0, 0.0, 1024.0, 512.0, 1)
        assertEquals(listOf(SourceTileBounds(0, 0, 512, 512, 1), SourceTileBounds(512, 0, 1024, 512, 1)), boundary)
        val first = SourceTileBounds(0, 0, 10, 10, 2); val same = SourceTileBounds(0, 0, 10, 10, 2)
        assertNotSame(first, same); assertEquals(first, same); assertEquals(first.hashCode(), same.hashCode())
        assertEquals(1, setOf(first, same).size)
        assertEquals(2, setOf(first, first.copy(sample = 4)).size)
    }

    @Test fun invalidCoordinatesAndExcessiveViewportsAreRefused() {
        for (scale in listOf(Double.NaN, Double.POSITIVE_INFINITY)) try { tall.sampleFor(scale); fail("Nonfinite scale") } catch (_: IllegalArgumentException) { }
        try { tall.tilesFor(Double.NaN, 0.0, 100.0, 100.0, 1); fail("Nonfinite viewport") } catch (_: IllegalArgumentException) { }
        try { tall.tilesFor(0.0, 0.0, 100.0, 100.0, 3); fail("Non-power sample") } catch (_: IllegalArgumentException) { }
        try { SourceTilePyramid(100_000, 100_000).whole(); fail("Unbounded tile list") } catch (_: IllegalArgumentException) { }
    }
}
