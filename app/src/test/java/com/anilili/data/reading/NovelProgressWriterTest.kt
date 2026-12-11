package com.anilili.data.reading

import com.anilili.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NovelProgressWriterTest {
    private fun mark(chapter: String, offset: Int): NovelProgressMark {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source)
        return NovelProgressMark("default", ref, chapter, "text-sha256-" + "a".repeat(64), offset, offset, null to 0L)
    }

    @Test fun finalPositionSurvivesSlowDiskAndTheNextChapterStartsAfterItsFlush() = runTest {
        val saved = mutableListOf<NovelProgressMark>()
        val gate = CompletableDeferred<Unit>()
        val writer = NovelProgressWriter(backgroundScope, { true }, {
            if (saved.isEmpty()) gate.await()
            saved += it
        }, { fail("Unexpected write failure") })
        writer.position(mark("chapter-a", 1)); runCurrent()
        for (offset in 2..100) writer.position(mark("chapter-a", offset))
        val flushed = writer.flush()!!
        assertFalse(flushed.isCompleted)
        gate.complete(Unit); runCurrent(); flushed.await()
        assertEquals(listOf(1, 100), saved.map { it.offset })
        writer.position(mark("chapter-b", 10))
        val next = writer.flush()!!
        runCurrent(); next.await()
        assertEquals("chapter-a", saved[1].unitId); assertEquals(100, saved[1].offset)
        assertEquals("chapter-b", saved.last().unitId)
    }

    @Test fun retiredSessionCompletesItsBarrierWithoutWriting() = runTest {
        val writer = NovelProgressWriter(backgroundScope, { false }, { fail("Retired progress written") }, { fail("Not an error") })
        writer.position(mark("chapter", 1)); val done = writer.flush()!!
        runCurrent(); done.await()
    }

    @Test fun storageFailureIsReportedAndDoesNotPoisonTheNextWrite() = runTest {
        var errors = 0
        val saved = mutableListOf<Int>()
        val writer = NovelProgressWriter(backgroundScope, { true }, {
            if (it.offset == 1) throw java.io.IOException("fixture")
            saved += it.offset
        }, { errors++ })
        writer.position(mark("chapter", 1)); val failed = writer.flush()!!
        runCurrent()
        try { failed.await(); fail("Failed flush accepted") } catch (_: java.io.IOException) { }
        assertEquals(1, errors)
        writer.position(mark("chapter", 2)); val recovered = writer.flush()!!
        runCurrent(); recovered.await()
        assertEquals(listOf(2), saved)
    }
}
