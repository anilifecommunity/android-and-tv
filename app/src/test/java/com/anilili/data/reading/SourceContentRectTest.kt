package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class SourceContentRectTest {
    private fun page(width: Int, height: Int, background: Int, content: SourceContentRect? = null): IntArray =
        IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            if (content != null && x in content.left until content.right && y in content.top until content.bottom)
                (200 + (x * 7 + y * 13) % 40 shl 16) or (30 + x * 3 % 40 shl 8) or (30 + y * 5 % 40)
            else background
        }
    private fun find(pixels: IntArray, width: Int, height: Int) = findSourceContentRect(width, height) { x, y -> pixels[y * width + x] }

    @Test fun blackBandsWhiteMarginsAndUnpaddedArtworkMatchPinnedExamples() {
        val bottom = SourceContentRect(0, 0, 64, 70)
        assertEquals(bottom, find(page(64, 100, 0, bottom), 64, 100))
        val margins = SourceContentRect(8, 6, 72, 74)
        assertEquals(margins, find(page(80, 80, 0xffffff, margins), 80, 80))
        val full = SourceContentRect(0, 0, 40, 40)
        assertEquals(full, find(page(40, 40, 0, full), 40, 40))
    }

    @Test fun noiseToleranceDoesNotEatBrightArtworkAndFlatPanelsKeepTheirCenter() {
        val pixels = page(64, 100, 0, SourceContentRect(0, 0, 64, 70))
        for (y in 80 until 90) pixels[y * 64 + 5] = 8 shl 8
        assertEquals(70, find(pixels, 64, 100).bottom)
        pixels[95 * 64 + 5] = 200 shl 16
        assertEquals(96, find(pixels, 64, 100).bottom)
        assertEquals(SourceContentRect(40, 40, 60, 60), find(page(100, 100, 0), 100, 100))
    }

    @Test fun mappingToOriginalPixelsRoundsOutwardsAndKeepsASampledPixelOfInk() {
        assertEquals(SourceContentRect(70, 100, 730, 1500), SourceContentRect(8, 6, 72, 74).originalCoordinates(80, 80, 800, 1600))
        assertEquals(SourceContentRect(0, 0, 801, 1601), SourceContentRect(0, 0, 80, 80).originalCoordinates(80, 80, 801, 1601))
        for ((w, h) in listOf(0 to 10, 10 to 0, 2049 to 1, 1 to 2049)) {
            try { findSourceContentRect(w, h) { _, _ -> error("Invalid geometry accessed") }; fail("Unbounded scan accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
