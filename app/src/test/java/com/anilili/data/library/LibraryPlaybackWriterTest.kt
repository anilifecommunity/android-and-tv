package com.anilili.data.library

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LibraryPlaybackWriterTest {
    @Test fun leavingDrainsAcceptedSeedClockAndCompletionInOrder() = runBlocking<Unit> {
        val seen = mutableListOf<String>(); val gate = CompletableDeferred<Unit>()
        val ticket = LibraryWriteTicket("profile", 1, null)
        val writer = LibraryPlaybackWriter(this, ticket, { false }, { throw AssertionError(it) })
        val seed = writer.submit { origin -> assertSame(ticket, origin); gate.await(); seen += "seed" }
        val clock = writer.submit { seen += "clock" }
        val completed = writer.submit { seen += "complete" }
        writer.close(); assertFalse(completed.isCompleted); gate.complete(Unit)
        seed.await(); clock.await(); completed.await()
        assertEquals(listOf("seed", "clock", "complete"), seen)
    }

    @Test fun capacityIsBoundedAndAnOverflowCannotClaimSuccess() = runBlocking<Unit> {
        var errors = 0; val gate = CompletableDeferred<Unit>()
        val writer = LibraryPlaybackWriter(this, null, { false }, { errors++ })
        val first = writer.submit { gate.await() }; yield()
        val accepted = (1..32).map { writer.submit {} }
        val overflow = writer.submit { fail("Overflow action ran") }
        try { overflow.await(); fail("Overflow reported success") } catch (_: IOException) { }
        assertTrue(writer.saveFailed.value); assertEquals(1, errors)
        writer.close(); gate.complete(Unit); first.await(); accepted.forEach { it.await() }
    }

    @Test fun failedCompletionRetriesBeforeTheNextWriteAndDoesNotLoseTheAcceptedAction() = runBlocking<Unit> {
        var errors = 0; var next = false; var diskFull = true; var completed = false
        val writer = LibraryPlaybackWriter(this, null, { false }, { errors++ })
        val failed = writer.submit { if (diskFull) throw IOException("Storage full"); completed = true }
        try { failed.await(); fail("Failure reported success") } catch (_: IOException) { }
        assertTrue(writer.saveFailed.value)
        diskFull = false
        writer.submit { assertTrue(completed); next = true }.await(); writer.close()
        assertTrue(next); assertTrue(completed); assertEquals(1, errors); assertFalse(writer.saveFailed.value)
    }

    @Test fun restartAwaitsBacklogThenCapturesTheFinalClockBeforeClosingAdmission() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>(); val seen = mutableListOf<Long>()
        val writer = LibraryPlaybackWriter(this, null, { false }, {})
        writer.submit { gate.await(); seen += 1000L }
        writer.beforeQuiesce = { writer.submit { seen += 12345L } }
        val switching = async { writer.quiesce() }
        yield(); assertFalse(switching.isCompleted)
        gate.complete(Unit); switching.await()
        assertEquals(listOf(1000L, 12345L), seen)
        try { writer.submit { fail("Clock admitted after restart fence") }.await(); fail("Paused write succeeded") }
        catch (_: IOException) {}
        writer.resume(); writer.submit { seen += 15000L }.await(); writer.close()
        assertEquals(15000L, seen.last())
    }

    @Test fun closedWriterKeepsFailedAcceptedSavesForRestartRetry() = runBlocking<Unit> {
        var diskFull = true; var committed = false; var settled = false
        val writer = LibraryPlaybackWriter(this, null, { false }, {}, settled = { settled = true })
        try { writer.submit { if (diskFull) throw IOException("Full"); committed = true }.await() }
        catch (_: IOException) {}
        writer.close(); yield()
        assertFalse(settled)
        try { writer.quiesce(); fail("Unsaved history allowed restart") } catch (_: IOException) {}
        diskFull = false; writer.quiesce()
        assertTrue(committed); assertTrue(settled)
    }

    @Test fun privateChoiceIsCapturedWhenQueuedAndDisposalStillAcceptsTheSynchronousFinalClock() = runBlocking<Unit> {
        var hidden = true; var calls = 0
        val writer = LibraryPlaybackWriter(this, null, { hidden }, { throw AssertionError(it) })
        val privateWrite = writer.submit { calls++ }; hidden = false
        writer.closeAfterCallbacks()
        val finalClock = writer.submit { calls++ }
        privateWrite.await(); finalClock.await(); assertEquals(1, calls)
    }
}
