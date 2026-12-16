package com.anilili.data.reading

import android.app.Application
import android.graphics.Bitmap
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceTileCacheTest {
    private val first = SourceTileBounds(0, 0, 4, 4, 1)
    private val second = SourceTileBounds(4, 0, 8, 4, 1)

    @Test fun overlappingRequestsDecodeOnceAndFramesOutliveCacheShutdown() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val cache = SourceTileCache(128) { calls++; started.complete(Unit); gate.await(); bitmap }
        val a = async { cache.acquire(first)!! }
        withTimeout(5000) { started.await() }
        val b = async { cache.acquire(first)!! }
        gate.complete(Unit)
        val frameA = withTimeout(5000) { a.await() }
        val frameB = withTimeout(5000) { b.await() }
        try {
            assertEquals(1, calls); assertSame(frameA.bitmap, frameB.bitmap)
            cache.close()
            assertFalse(bitmap.isRecycled); assertEquals(0, cache.cachedBytes)
            frameA.close(); assertFalse(bitmap.isRecycled)
        } finally { frameA.close(); frameB.close(); cache.close() }
        assertTrue(bitmap.isRecycled)
    }

    @Test fun evictionKeepsVisibleTilesAliveAndSnapshotReferencesAreIndependent() = runBlocking<Unit> {
        val bitmaps = mutableListOf<Bitmap>()
        val cache = SourceTileCache(64) { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).also(bitmaps::add) }
        val firstFrame = cache.acquire(first)!!
        val secondFrame = cache.acquire(second)!!
        val snapshot = cache.snapshot(listOf(first, second, second))
        try {
            assertTrue(cache.cachedBytes <= 64)
            assertEquals(listOf(second), snapshot.map { it.first })
            assertFalse(bitmaps[0].isRecycled)
            firstFrame.close(); assertTrue(bitmaps[0].isRecycled)
            cache.close(); secondFrame.close()
            assertFalse(bitmaps[1].isRecycled)
        } finally {
            firstFrame.close(); secondFrame.close(); snapshot.forEach { it.second.close() }; cache.close()
        }
        assertTrue(bitmaps.all { it.isRecycled })
    }

    @Test fun oversizedOrFailedTilesAreNotCachedAndCanBeRetried() = runBlocking<Unit> {
        var calls = 0
        val oversized = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val cache = SourceTileCache(64) {
            when (calls++) { 0 -> null; 1 -> oversized; else -> Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
        }
        try {
            assertNull(cache.acquire(first)); assertNull(cache.acquire(first))
            assertTrue(oversized.isRecycled); assertEquals(0, cache.cachedBytes)
            cache.acquire(first)!!.use { assertFalse(it.bitmap.isRecycled) }
            assertEquals(3, calls)
        } finally { cache.close() }
    }

    @Test fun closingDuringDecodeDiscardsTheResultAndBlocksNewRequests() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val cache = SourceTileCache(64) { started.complete(Unit); gate.await(); bitmap }
        val requested = async { runCatching { cache.acquire(first) } }
        withTimeout(5000) { started.await() }
        val closing = async(start = CoroutineStart.UNDISPATCHED) { cache.close() }
        gate.complete(Unit)
        assertTrue(withTimeout(5000) { requested.await() }.exceptionOrNull() is IllegalStateException)
        withTimeout(5000) { closing.await() }
        assertTrue(bitmap.isRecycled); assertEquals(0, cache.cachedBytes)
        try { cache.acquire(first); fail("Closed cache admitted a request") } catch (_: IllegalStateException) { }
    }

    @Test fun cancellationAfterANativeDecodeReleasesItsUnpublishedBitmap() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val cache = SourceTileCache(64) { withContext(NonCancellable) { started.complete(Unit); gate.await(); bitmap } }
        val requested = async { cache.acquire(first) }
        withTimeout(5000) { started.await() }
        requested.cancel(); gate.complete(Unit)
        withTimeout(5000) { requested.join() }
        assertTrue(bitmap.isRecycled); assertEquals(0, cache.cachedBytes)
        cache.close()
    }
}
