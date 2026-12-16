package com.anilili.data.reading

import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReadingProgressWritersTest {
    @Test fun closingStopsAdmissionAndRetainsAFailedFinalSaveUntilTheSameActorCanRetry() = runBlocking<Unit> {
        val inventory = ReadingProgressWriters()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        var failing = true; var saved = 0
        try {
            val writer = ReadingProgressWriter<Int>(workers, { true }, {
                if (failing) throw IOException("Fixture storage full")
                saved = it
            }, {}, inventory)
            writer.position(7)
            val final = requireNotNull(writer.close())
            assertTrue(inventory.hasRetained)
            try { withTimeout(5000) { final.await() }; fail("Failed close accepted") } catch (_: IOException) {}
            assertTrue(inventory.hasRetained); writer.position(9)
            failing = false
            withTimeout(5000) { inventory.flushAll() }
            assertEquals(7, saved); assertFalse(inventory.hasRetained)
            assertFalse(writer.saveFailed.value)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun explicitDiscardReleasesAClosedFailedActorWithoutInventingACommittedPosition() = runBlocking<Unit> {
        val inventory = ReadingProgressWriters()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val writer = ReadingProgressWriter<Int>(workers, { true }, { throw IOException("Fixture storage full") }, {}, inventory)
            writer.position(4)
            try { withTimeout(5000) { writer.close()!!.await() }; fail("Failed close accepted") } catch (_: IOException) {}
            assertTrue(inventory.hasRetained)
            writer.discardPending()
            assertFalse(inventory.hasRetained); assertNull(writer.flush())
            withTimeout(5000) { inventory.flushAll() }
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }
    @Test fun quiescenceIncludesOfflineActorsAndWaitsForEveryAcceptedFinalPosition() = runBlocking<Unit> {
        val inventory = ReadingProgressWriters()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val saved = mutableListOf<String>()
            val online = ReadingProgressWriter<Int>(workers, { true }, { saved += "online:$it" }, {}, inventory)
            val offline = ReadingProgressWriter<Int>(workers, { true }, {
                if (!entered.isCompleted) entered.complete(Unit)
                gate.await(); saved += "offline:$it"
            }, {}, inventory)
            online.position(1); offline.position(1)
            withTimeout(5000) { entered.await() }
            online.position(9); offline.position(7)
            val switching = async { inventory.flushAll() }
            yield(); assertFalse(switching.isCompleted)
            gate.complete(Unit); withTimeout(5000) { switching.await() }
            assertTrue("online:9" in saved); assertTrue("offline:7" in saved)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun failedOfflineFinalSaveBlocksQuiescenceAndRemainsRetryable() = runBlocking<Unit> {
        val inventory = ReadingProgressWriters()
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        var failing = true
        var saved = 0
        try {
            val offline = ReadingProgressWriter<Int>(workers, { true }, {
                if (failing) throw IOException("Fixture storage full")
                saved = it
            }, {}, inventory)
            offline.position(8)
            try { withTimeout(5000) { inventory.flushAll() }; fail("Switch ignored an offline save failure") }
            catch (_: IOException) {}
            assertTrue(offline.saveFailed.value); assertEquals(0, saved)
            failing = false
            withTimeout(5000) { inventory.flushAll() }
            assertEquals(8, saved); assertFalse(offline.saveFailed.value)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
