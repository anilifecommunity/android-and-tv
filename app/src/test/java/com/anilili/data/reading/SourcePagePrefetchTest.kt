package com.anilili.data.reading

import com.anilili.data.extensions.SourceImageFile
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourcePagePrefetchTest {
    @get:Rule val directory = TemporaryFolder()
    private val files = mutableListOf<SourceImageFile>()
    private val released = mutableListOf<Int>()
    private fun image(index: Int): SourceImageFile {
        val file = directory.newFile().apply { writeBytes(byteArrayOf(1)) }
        return SourceImageFile(file, 1, 1) { released += index }.also(files::add)
    }

    @Test fun oneAdjacentFileTransfersToTheVisiblePageWithoutAnotherFetch() = runBlocking {
        val fetched = mutableListOf<Int>()
        val verified = mutableListOf<Int>()
        val queue = SourcePagePrefetch(5, { fetched += it; image(it) }, { verified += it })
        queue.prefetch(1); queue.prefetch(1)
        val page = queue.load(1)
        assertSame(files.single(), page)
        assertEquals(listOf(1), fetched)
        assertEquals(listOf(1, 1), verified)
        queue.clear()
        assertTrue(page.file.exists())
        page.close(); page.close()
        assertEquals(listOf(1), released)
    }

    @Test fun changingTheAdjacentWindowAndStoppingReleaseEveryRetainedFile() = runBlocking {
        val queue = SourcePagePrefetch(5, { image(it) }, {})
        queue.prefetch(1); queue.prefetch(2)
        assertFalse(files[0].file.exists()); assertTrue(files[1].file.exists())
        assertEquals(listOf(1), released)
        queue.prefetch(5)
        assertEquals(listOf(1, 2), released)
        queue.prefetch(3)
        val stopping = launch { cancel(); queue.clear() }
        stopping.join(); queue.clear()
        assertTrue(files.none { it.file.exists() })
        assertEquals(listOf(1, 2, 3), released)
    }

    @Test fun foregroundWaitsForOnlyTheAlreadyStartedFetchAndDropsAStaleAdjacentFile() = runBlocking {
        val started = mutableListOf<Int>()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val queue = SourcePagePrefetch(5, { index ->
            started += index
            if (index == 1) { entered.complete(Unit); finish.await() }
            image(index)
        }, {})
        val adjacent = async { queue.prefetch(1) }
        entered.await()
        val foreground = async { queue.load(3) }
        yield()
        assertEquals(listOf(1), started)
        assertFalse(foreground.isCompleted)
        finish.complete(Unit); adjacent.await()
        val page = foreground.await()
        assertEquals(listOf(1, 3), started)
        assertEquals(listOf(1), released)
        page.close(); queue.clear()
    }

    @Test fun anInFlightAdjacentPageBecomesCurrentWithoutBeingFetchedTwice() = runBlocking {
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val queue = SourcePagePrefetch(5, { index ->
            calls++; entered.complete(Unit); finish.await(); image(index)
        }, {})
        val adjacent = async { queue.prefetch(1) }
        entered.await()
        val foreground = async { queue.load(1) }
        yield(); finish.complete(Unit); adjacent.await()
        val page = foreground.await()
        assertEquals(1, calls)
        page.close(); queue.clear()
    }

    @Test fun failedReadAheadCanBeRetriedNormallyAndStaleCachedAuthorityIsRejected() = runBlocking {
        var calls = 0
        var current = true
        val queue = SourcePagePrefetch(5, { index ->
            if (++calls == 1) throw IOException("Fixture network failure")
            image(index)
        }, { check(current) })
        try { queue.prefetch(1); fail("Failed read-ahead accepted") } catch (_: IOException) { }
        val retry = queue.load(1)
        assertEquals(2, calls); retry.close()
        queue.prefetch(2)
        current = false
        try { queue.load(2); fail("Stale cached authority accepted") } catch (_: IllegalStateException) { }
        queue.clear()
        assertTrue(files.none { it.file.exists() })
    }

    @Test fun cancellationBeforePublicationClosesTheNewFile() = runBlocking {
        val queue = SourcePagePrefetch(5, { index -> image(index).also { currentCoroutineContext().cancel() } }, {})
        val task = launch { queue.prefetch(1) }
        task.join()
        assertTrue(task.isCancelled)
        queue.clear()
        assertEquals(listOf(1), released)
        assertFalse(files.single().file.exists())
    }

    @Test fun cancellationWhileRevalidatingTheCachedFileDoesNotLeakItsOwnership() = runBlocking {
        var rechecking = false
        val entered = CompletableDeferred<Unit>()
        val queue = SourcePagePrefetch(5, { image(it) }, {
            if (rechecking) { entered.complete(Unit); awaitCancellation() }
        })
        queue.prefetch(1)
        rechecking = true
        val foreground = launch { queue.load(1).close() }
        entered.await(); foreground.cancelAndJoin(); queue.clear()
        assertEquals(listOf(1), released)
        assertFalse(files.single().file.exists())
    }
}
