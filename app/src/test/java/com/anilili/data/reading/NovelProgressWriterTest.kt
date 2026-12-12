package com.anilili.data.reading

import com.anilili.data.model.*
import com.anilili.data.storage.StaleAccountScopeException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NovelProgressWriterTest {
    @Test fun anExplicitlyAbandonedFailedPositionDoesNotBlockTheNextUnit() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val saved = mutableListOf<Int>()
            val writer = ReadingProgressWriter<Int>(workers, { true }, {
                if (it == 1) throw java.io.IOException("Storage full")
                saved += it
            }, {})
            writer.position(1)
            try { withTimeout(5000) { writer.flush()!!.await() }; fail("Failed flush accepted") }
            catch (_: java.io.IOException) { }
            assertTrue(writer.saveFailed.value)
            writer.discardPending(); assertNull(writer.flush())
            assertFalse(writer.saveFailed.value)
            writer.position(2); withTimeout(5000) { writer.flush()!!.await() }
            assertEquals(setOf(2), saved.toSet())
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    private fun mark(chapter: String, offset: Int): NovelProgressMark {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source)
        return NovelProgressMark("default", ref, chapter, "text-sha256-" + "a".repeat(64), offset, offset, null to 0L)
    }

    @Test fun finalPositionSurvivesSlowDiskAndTheNextChapterStartsAfterItsFlush() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val saved = mutableListOf<NovelProgressMark>()
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
                if (saved.isEmpty()) { started.complete(Unit); gate.await() }
                saved += it
            }, { fail("Unexpected write failure") })
            writer.position(mark("chapter-a", 1)); withTimeout(5000) { started.await() }
            for (offset in 2..100) writer.position(mark("chapter-a", offset))
            val flushed = writer.flush()!!
            assertFalse(flushed.isCompleted)
            gate.complete(Unit); withTimeout(5000) { flushed.await() }
            assertEquals(listOf(1, 100), saved.map { it.offset })
            writer.position(mark("chapter-b", 10))
            val next = writer.flush()!!
            withTimeout(5000) { next.await() }
            assertEquals("chapter-a", saved[1].unitId); assertEquals(100, saved[1].offset)
            assertEquals("chapter-b", saved.last().unitId)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun retiredSessionCompletesItsBarrierWithoutWriting() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val writer = ReadingProgressWriter<NovelProgressMark>(workers, { false }, { fail("Retired progress written") }, { fail("Not an error") })
            writer.position(mark("chapter", 1)); val done = writer.flush()!!
            withTimeout(5000) { done.await() }
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun storageFailureIsReportedAndDoesNotPoisonTheNextWrite() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            var errors = 0
            val saved = mutableListOf<Int>()
            val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
                if (it.offset == 1) throw java.io.IOException("fixture")
                saved += it.offset
            }, { errors++ })
            writer.position(mark("chapter", 1)); val failed = writer.flush()!!
            try { withTimeout(5000) { failed.await() }; fail("Failed flush accepted") } catch (_: java.io.IOException) { }
            assertEquals(1, errors)
            assertTrue(writer.saveFailed.value)
            writer.position(mark("chapter", 2)); val recovered = writer.flush()!!
            withTimeout(5000) { recovered.await() }
            // A final flush can follow an already committed autosave of the same position.
            assertEquals(setOf(2), saved.toSet())
            assertFalse(writer.saveFailed.value)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun laterTicksAndFlushesCannotReplaceAnEarlierQueuedBarrier() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val saved = mutableListOf<NovelProgressMark>()
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
                if (saved.isEmpty()) { entered.complete(Unit); gate.await() }
                saved += it
            }, { fail("Unexpected failure") })
            writer.position(mark("first", 1)); withTimeout(5000) { entered.await() }
            writer.position(mark("first", 100)); val first = writer.flush()!!
            writer.position(mark("second", 2)); val second = writer.flush()!!
            writer.position(mark("second", 3)); val third = writer.flush()!!
            assertFalse(first.isCompleted); assertFalse(second.isCompleted); assertFalse(third.isCompleted)
            gate.complete(Unit)
            withTimeout(5000) { awaitAll(first, second, third) }
            assertEquals(listOf("first" to 1, "first" to 100, "second" to 2, "second" to 3), saved.map { it.unitId to it.offset })
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun aFailedFinalPositionCanBeRetriedWithoutMovingAgain() = runBlocking<Unit> {
        for (owner in listOf(coroutineContext, Dispatchers.Unconfined)) {
            val workers = CoroutineScope(owner + SupervisorJob())
            try {
                var full = true
                var errors = 0
                val saved = mutableListOf<Int>()
                val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
                    if (full) throw java.io.IOException("Full storage fixture")
                    saved += it.offset
                }, { errors++ })
                writer.position(mark("chapter", 42))
                val first = writer.flush()!!
                try { withTimeout(5000) { first.await() }; fail("Failed save accepted") } catch (_: java.io.IOException) { }
                full = false
                val retry = writer.flush()!!
                assertNotSame(first, retry)
                withTimeout(5000) { retry.await() }
                assertEquals(listOf(42), saved); assertTrue(errors in 1..2)
            } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun aRetiredAccountIsNotRetriedOrReportedAsFullStorage() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val saved = mutableListOf<String>()
            val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
                if (it.unitId == "old") throw StaleAccountScopeException()
                saved += it.unitId
            }, { fail("Retired account reported as a storage failure") })
            writer.position(mark("old", 1)); withTimeout(5000) { writer.flush()!!.await() }
            writer.position(mark("new", 2)); withTimeout(5000) { writer.flush()!!.await() }
            assertEquals(setOf("new"), saved.toSet())
            assertTrue(saved.size in 1..2)
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun closingTheWriterCompletesItsInFlightBarrier() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, {
            entered.complete(Unit); awaitCancellation()
        }, { fail("Not a storage failure") })
        writer.position(mark("chapter", 1)); val pending = writer.flush()!!
        withTimeout(5000) { entered.await() }
        workers.coroutineContext[Job]!!.cancelAndJoin()
        assertTrue(pending.isCompleted)
        try { pending.await(); fail("Closed writer accepted a save") } catch (_: CancellationException) { }
    }

    @Test fun anAlreadyClosedOwnerCannotLeaveAnUnresolvedFlush() = runBlocking<Unit> {
        val workers = CoroutineScope(coroutineContext + SupervisorJob())
        workers.coroutineContext[Job]!!.cancelAndJoin()
        val writer = ReadingProgressWriter<NovelProgressMark>(workers, { true }, { fail("Closed owner wrote") }, { fail("Not a storage failure") })
        writer.position(mark("chapter", 1))
        val pending = writer.flush()!!
        assertTrue(pending.isCompleted)
        try { pending.await(); fail("Closed owner accepted a save") }
        catch (_: IllegalStateException) { }
    }
}
