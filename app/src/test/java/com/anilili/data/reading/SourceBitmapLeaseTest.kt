package com.anilili.data.reading

import android.app.Application
import android.graphics.Bitmap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceBitmapLeaseTest {
    @Test fun droppingTheCacheOwnerDoesNotRecycleTheDisplayedFrame() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val cached = SourceBitmapLease.own(bitmap)
        val frame = cached.acquire()
        assertEquals(bitmap.allocationByteCount, cached.bytes)
        cached.close(); cached.close()
        assertFalse(bitmap.isRecycled)
        assertSame(bitmap, frame.bitmap)
        frame.close(); frame.close()
        assertTrue(bitmap.isRecycled)
        try { frame.bitmap; fail("Closed frame remained drawable") } catch (_: IllegalStateException) { }
        try { cached.acquire(); fail("Closed cache owner admitted a new frame") } catch (_: IllegalStateException) { }
    }

    @Test fun overlappingFramesKeepTheBitmapUntilTheLastFrameLeaves() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val owner = SourceBitmapLease.own(bitmap)
        val previous = owner.acquire()
        val next = owner.acquire()
        previous.close(); owner.close()
        assertFalse(bitmap.isRecycled); assertSame(bitmap, next.bitmap)
        next.close()
        assertTrue(bitmap.isRecycled)
        try { SourceBitmapLease.own(bitmap); fail("Recycled bitmap admitted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun racingReferenceAcquisitionAndOwnerReleaseNeverExposesARecycledBitmap() {
        val workers = Executors.newFixedThreadPool(2)
        try {
            repeat(64) {
                val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                val owner = SourceBitmapLease.own(bitmap)
                val gate = CountDownLatch(1)
                val frame = workers.submit<SourceBitmapLease?> {
                    check(gate.await(5, TimeUnit.SECONDS))
                    try { owner.acquire() } catch (_: IllegalStateException) { null }
                }
                val release = workers.submit { check(gate.await(5, TimeUnit.SECONDS)); owner.close() }
                gate.countDown()
                val acquired = frame.get(5, TimeUnit.SECONDS)
                release.get(5, TimeUnit.SECONDS)
                acquired?.let { assertFalse(it.bitmap.isRecycled); it.close() }
                assertTrue(bitmap.isRecycled)
            }
        } finally { workers.shutdownNow() }
    }
}
