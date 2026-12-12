package com.anilili.data.reading

import kotlin.math.floor

internal data class ReaderAutoScrollStep(val pixels: Int = 0, val advancePage: Boolean = false)

/** Pinned reader pacing with a monotonic clock and a frame-rate-independent 0.3-second ramp. */
internal class ReaderAutoScrollClock {
    private var last: Long? = null
    private var graceMillis = 0L
    private var ease = 0.0
    private var carry = 0.0
    private var pageClock = 0.0

    fun tick(nowMillis: Long, speed: Double, paged: Boolean, paused: Boolean): ReaderAutoScrollStep {
        require(nowMillis >= 0 && speed.isFinite())
        val previous = last
        last = nowMillis
        val elapsed = if (previous != null && nowMillis >= previous) nowMillis - previous else 0L
        val dt = minOf(elapsed, 50) / 1000.0
        graceMillis = if (paused) 400 else maxOf(0, graceMillis - elapsed)
        if (previous == null) return ReaderAutoScrollStep()
        val waiting = paused || graceMillis > 0
        ease = if (waiting) maxOf(0.0, ease - dt / 0.3) else minOf(1.0, ease + dt / 0.3)
        val rate = (speed.coerceIn(1.0, 10.0) - 1) / 9
        if (paged) {
            // A touch must not turn a page while the rate eases down.
            if (waiting) { pageClock = 0.0; return ReaderAutoScrollStep() }
            pageClock += dt * ease
            if (pageClock >= 14.0 - rate * 12.5) { pageClock = 0.0; return ReaderAutoScrollStep(advancePage = true) }
            return ReaderAutoScrollStep()
        }
        val distance = (15 + rate * 245) * ease * dt + carry
        val whole = floor(distance).toInt()
        carry = distance - whole
        return ReaderAutoScrollStep(pixels = whole)
    }
}
