package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class SourceTileViewportTest {
    @Test fun croppedContentControlsFitPanZoomFractionAndTilesWithoutChangingImageCoordinates() {
        val content = SourceContentRect(100, 200, 900, 1800)
        val view = SourceTileViewport(1000, 2000, 400, 400, 0.5, content = content)
        assertEquals(100.0, view.left, 0.0); assertEquals(200.0, view.top, 0.0)
        assertEquals(0.0, view.fraction, 0.0)
        assertEquals(1000.0, view.maxTop, 0.0)
        val bottom = view.shift(0.0, -10_000.0)
        assertEquals(content, bottom.content); assertEquals(1.0, bottom.fraction, 0.0)
        assertEquals(1800.0, bottom.bottom, 0.0)
        val zoomed = view.rescale(1.0, 100.0, 100.0)
        assertEquals(content, zoomed.content)
        assertEquals(300.0, zoomed.left + 100 / zoomed.scale, 0.0)
        assertTrue(zoomed.tiles(SourceTilePyramid(1000, 2000), 1024 * 1024).isNotEmpty())
        val fitted = SourceTileViewport(1000, 2000, 1000, 1000, 0.5, content = content)
        assertEquals(300.0, fitted.screenLeft, 0.0); assertEquals(100.0, fitted.screenTop, 0.0)
        assertEquals(1.0, fitted.fraction, 0.0)
        try { SourceTileViewport(1000, 2000, 400, 400, 1.0, content = SourceContentRect(0, 0, 1001, 1)); fail("Crop escapes image") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun sourceBandClampsAndCentersWithoutAnotherDensityConversion() {
        val page = SourceTileViewport(1000, 2000, 500, 800, 0.5, -20.0, 5000.0)
        assertEquals(0.0, page.left, 0.0); assertEquals(400.0, page.top, 0.0)
        assertEquals(1000.0, page.right, 0.0); assertEquals(2000.0, page.bottom, 0.0)
        assertTrue(page.tiles(SourceTilePyramid(1000, 2000), 8 * 1024 * 1024).all { it.sample == 2 })
        val small = SourceTileViewport(100, 200, 500, 800, 1.0)
        assertEquals(200.0, small.screenLeft, 0.0); assertEquals(300.0, small.screenTop, 0.0)
    }

    @Test fun zoomKeepsTheSourcePointUnderTheGestureAndPanUsesPhysicalPixels() {
        val original = SourceTileViewport(4000, 4000, 1000, 1000, 0.5, 1000.0, 1000.0)
        val zoomed = original.rescale(1.0, 250.0, 750.0)
        assertEquals(1500.0, zoomed.left + (250 - zoomed.screenLeft) / zoomed.scale, 0.0001)
        assertEquals(2500.0, zoomed.top + (750 - zoomed.screenTop) / zoomed.scale, 0.0001)
        val shifted = original.shift(-100.0, -200.0)
        assertEquals(1200.0, shifted.left, 0.0); assertEquals(1400.0, shifted.top, 0.0)
    }

    @Test fun longStripsAndHugeWindowsFitTheTileBudgetWithoutHugeAllocations() {
        val pyramid = SourceTilePyramid(10_000, 100_000, 256)
        val view = SourceTileViewport(10_000, 100_000, 1920, 1080, 1.0, 2000.0, 40000.0)
        val tiles = view.tiles(pyramid, 512 * 1024)
        assertTrue(tiles.isNotEmpty()); assertTrue(tiles.sumOf(::sourceTilePixelBytes) <= 512 * 1024)
        assertTrue(tiles.all { it.sample > 1 && it.left >= 0 && it.top >= 0 && it.right <= 10_000 && it.bottom <= 100_000 })
        val giant = SourceTileViewport(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, 1.0)
        val bounded = giant.tiles(SourceTilePyramid(Int.MAX_VALUE, Int.MAX_VALUE, 256), 1024 * 1024)
        assertTrue(bounded.size <= 4096); assertTrue(bounded.sumOf(::sourceTilePixelBytes) <= 1024 * 1024)
    }

    @Test fun allowanceFollowsTheCurrentHeapPolicyWindowAndConservativeCap() {
        val mib = 1024 * 1024L
        val small = sourceTileMemoryBudget(256 * mib, true, true, 1920, 1080)
        assertTrue(small in 1..16 * 1024 * 1024)
        assertTrue(small <= com.anilili.data.device.imageMemoryCacheBytes(256 * mib, true, true))
        assertTrue(sourceTileMemoryBudget(8_000 * mib, false, false, Int.MAX_VALUE, Int.MAX_VALUE) <= 32 * 1024 * 1024)
        assertEquals(16, sourceTileMemoryBudget(256 * mib, true, true, 1, 1))
        assertEquals(0, sourceTileMemoryBudget(0, true, true, 1920, 1080))
        assertEquals(0, sourceTileMemoryBudget(256 * mib, true, true, 0, 1080))
    }

    @Test fun invalidGeometryAndUnusableBudgetsAreRejected() {
        for (scale in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE)) {
            try { SourceTileViewport(1000, 1000, 500, 500, scale); fail("Invalid scale") } catch (_: IllegalArgumentException) { }
        }
        val view = SourceTileViewport(1000, 1000, 500, 500, 1.0)
        try { view.tiles(SourceTilePyramid(1000, 1000), 0); fail("Missing budget") } catch (_: IllegalArgumentException) { }
        try { view.tiles(SourceTilePyramid(100, 100), 1024); fail("Another page's pyramid") } catch (_: IllegalArgumentException) { }
    }
}
