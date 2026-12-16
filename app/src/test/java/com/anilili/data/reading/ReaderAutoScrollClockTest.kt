package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class ReaderAutoScrollClockTest {
    private fun distance(speed: Double, frameMillis: Long): Int {
        val clock = ReaderAutoScrollClock()
        clock.tick(0, speed, false, false)
        return (frameMillis..10_000L step frameMillis).sumOf { clock.tick(it, speed, false, false).pixels }
    }

    @Test fun slowSpeedsRetainFractionalPixelsAndPacingDoesNotDependOnFrameRate() {
        assertTrue(distance(1.0, 10) in 146..150)
        assertTrue(distance(10.0, 10) in 2550..2600)
        assertTrue(abs(distance(5.0, 10) - distance(5.0, 20)) <= 4)
        assertEquals(distance(1.0, 10), distance(-10.0, 10))
        assertEquals(distance(10.0, 10), distance(50.0, 10))
    }

    @Test fun longFrameDelaysAndAResetClockCannotJumpHalfAChapter() {
        val clock = ReaderAutoScrollClock()
        for (time in 0L..500L step 50) clock.tick(time, 10.0, false, false)
        assertTrue(clock.tick(50_000, 10.0, false, false).pixels in 0..14)
        assertEquals(0, clock.tick(1, 10.0, false, false).pixels)
        assertEquals(ReaderAutoScrollStep(), ReaderAutoScrollClock().tick(50_000, 10.0, true, false))
    }

    @Test fun touchingEasesToAStopAndWaitsFourHundredMillisecondsBeforeResuming() {
        val clock = ReaderAutoScrollClock()
        for (time in 0L..1_000L step 50) clock.tick(time, 10.0, false, false)
        val slowing = (1_050L..2_000L step 50).map { clock.tick(it, 10.0, false, true).pixels }
        assertTrue(slowing.first() > 0)
        assertEquals(0, slowing.last())
        for (time in 2_050L..2_350L step 50) assertEquals(0, clock.tick(time, 10.0, false, false).pixels)
        assertTrue(clock.tick(2_400, 10.0, false, false).pixels > 0)
        val firstTouch = ReaderAutoScrollClock()
        firstTouch.tick(0, 10.0, false, true)
        for (time in 50L..350L step 50) assertEquals(0, firstTouch.tick(time, 10.0, false, false).pixels)
    }

    @Test fun pageDwellTracksTheSpeedAndTouchNeverFlipsAPage() {
        fun firstAdvance(speed: Double): Long {
            val clock = ReaderAutoScrollClock()
            clock.tick(0, speed, true, false)
            return (50L..15_000L step 50).first { clock.tick(it, speed, true, false).advancePage }
        }
        assertTrue(firstAdvance(10.0) in 1_600L..1_750L)
        assertTrue(firstAdvance(1.0) in 14_100L..14_250L)
        val clock = ReaderAutoScrollClock()
        for (time in 0L..1_450L step 50) assertFalse(clock.tick(time, 10.0, true, false).advancePage)
        for (time in 1_500L..2_000L step 50) assertFalse(clock.tick(time, 10.0, true, true).advancePage)
        for (time in 2_050L..3_500L step 50) assertFalse(clock.tick(time, 10.0, true, false).advancePage)
    }

    @Test fun invalidTimeAndNonfiniteSpeedsAreRejected() {
        for ((time, speed) in listOf(-1L to 3.0, 0L to Double.NaN, 0L to Double.POSITIVE_INFINITY)) {
            try { ReaderAutoScrollClock().tick(time, speed, false, false); fail("Invalid pacing input accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
