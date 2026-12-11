package com.anilili.data.reading

import com.anilili.data.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NovelProgressWriterTest {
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
            writer.position(mark("chapter", 2)); val recovered = writer.flush()!!
            withTimeout(5000) { recovered.await() }
            // A final flush can follow an already committed autosave of the same position.
            assertEquals(setOf(2), saved.toSet())
        } finally { workers.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
