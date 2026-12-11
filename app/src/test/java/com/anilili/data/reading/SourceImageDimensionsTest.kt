package com.anilili.data.reading

import com.anilili.data.extensions.requireSourceImageDimensions
import org.junit.Assert.fail
import org.junit.Test

class SourceImageDimensionsTest {
    @Test fun boundedRasterFallbackChoosesTheSharpestPowerOfTwoThatFits() {
        val budget = 1024 * 1024
        val sampled = sampledSourceRaster(100_000, 2000, budget)
        org.junit.Assert.assertEquals(64, sampled.sample)
        org.junit.Assert.assertTrue(sourceTilePixelBytes(sampled) <= budget)
        org.junit.Assert.assertTrue(100_000L / (sampled.sample / 2) > 2048)
        org.junit.Assert.assertEquals(4L, sourceTilePixelBytes(sampledSourceRaster(100_000, 2000, 4)))
        val wide = sampledSourceRaster(100_000, 1, budget)
        val tall = sampledSourceRaster(1, 100_000, budget)
        org.junit.Assert.assertTrue((wide.right.toLong() + wide.sample - 1) / wide.sample <= 2048)
        org.junit.Assert.assertTrue((tall.bottom.toLong() + tall.sample - 1) / tall.sample <= 2048)
    }
    @Test fun longStripBoundariesRemainReadableWithinTheSharedSourceLimit() {
        requireSourceImageDimensions(1, 1)
        requireSourceImageDimensions(100_000, 2000)
        requireSourceImageDimensions(2000, 100_000)
    }

    @Test fun malformedAndOverflowingHeadersCannotReachEitherImageDecoder() {
        for ((width, height) in listOf(0 to 1, 1 to 0, -1 to 1, 100_001 to 1, 1 to 100_001,
            100_000 to 2001, 100_000 to 100_000, Int.MAX_VALUE to Int.MAX_VALUE)) {
            try { requireSourceImageDimensions(width, height); fail("Unsafe image dimensions accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
