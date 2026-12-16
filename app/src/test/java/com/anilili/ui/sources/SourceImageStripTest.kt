package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class SourceImageStripTest {
    private val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
    private val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private val units = (1..5).map { SourceMediaUnit("profile", "a".repeat(64), media, "unit-$it", "private-$it", "Chapter $it", "$it",
        null, null, null, null, null, null, null) }
    private fun reader(index: Int, count: Int = 3) = SourceImageReaderState(units[index], false,
        pageIds = (0 until count).map { "image-sha256-" + it.toString(16).padStart(64, '0') },
        previous = units.getOrNull(index - 1), next = units.getOrNull(index + 1), account = AccountScope("profile", null), chapters = units)

    @Test fun appendIsLateSingleFlightAndKeepsOriginalChapterIdsAndRootIdentity() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = reader(0); val started = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>(); var calls = 0
        val strip = SourceImageStrip(root, workers, load = {
            assertSame(units[1], it); calls++; started.complete(Unit); gate.await(); reader(1)
        }, flush = {}, verify = {})
        try {
            strip.prepare(strip.snapshot.value.pages[0]); assertFalse(strip.preparing.value)
            strip.prepare(strip.snapshot.value.pages[1]); withTimeout(5000) { started.await() }
            repeat(20) { strip.prepare(strip.snapshot.value.pages[2]) }
            assertEquals(1, calls); gate.complete(Unit)
            val result = withTimeout(5000) { strip.snapshot.first { it.chapters.size == 2 } }
            assertSame(root, result.chapters.first()); assertSame(root, strip.active.value)
            assertEquals(listOf(0, 1, 2, 0, 1, 2), result.pages.map { it.page })
            assertEquals(root.pageIds, result.chapters.last().pageIds)
            assertEquals(6, result.pages.map { it.key }.distinct().size)
        } finally { strip.closeAndJoin(); workers.cancel() }
    }

    @Test fun threeChapterWindowEvictsOnlyAnOffscreenOwnerAndSurvivingKeysDoNotChange() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = reader(0)
        val strip = SourceImageStrip(root, workers, load = { reader(units.indexOf(it)) }, flush = {}, verify = {})
        try {
            strip.prepare(strip.snapshot.value.pages.last())
            withTimeout(5000) { strip.snapshot.first { it.chapters.size == 2 }; strip.preparing.first { !it } }
            strip.prepare(strip.snapshot.value.pages.last())
            val before = withTimeout(5000) { strip.snapshot.first { it.chapters.size == 3 }.also { strip.preparing.first { !it } } }
            strip.prepare(before.pages.last()); assertFalse(strip.preparing.value)
            val visible = before.pages[3]
            strip.visible(visible); strip.prepare(before.pages.last())
            val after = withTimeout(5000) { strip.snapshot.first { it.chapters.last().unit === units[3] } }
            assertFalse(strip.contains(root)); assertTrue(after.chapters.any { it === visible.reader })
            assertEquals(before.pages.drop(3).map { it.key }, after.pages.take(6).map { it.key })
            assertEquals(listOf(units[1], units[2], units[3]), after.chapters.map { it.unit })
        } finally { strip.closeAndJoin(); workers.cancel() }
    }

    @Test fun failureNeedsExplicitRetryAndRetirementRejectsLatePreparation() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = reader(0); var calls = 0; var fail = true
        val gate = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        val strip = SourceImageStrip(root, workers, load = {
            calls++
            if (fail) throw IOException("fixture")
            withContext(NonCancellable) { started.complete(Unit); gate.await() }
            reader(1)
        }, flush = {}, verify = {})
        try {
            val page = strip.snapshot.value.pages.last()
            strip.prepare(page); withTimeout(5000) { strip.failed.first { it }; strip.preparing.first { !it } }
            strip.prepare(page); assertEquals(1, calls); assertSame(root, strip.snapshot.value.chapters.single())
            fail = false; strip.prepare(page, retry = true); withTimeout(5000) { started.await() }
            strip.close(); gate.complete(Unit); strip.closeAndJoin()
            assertSame(root, strip.snapshot.value.chapters.single()); assertFalse(strip.contains(root))
        } finally { gate.complete(Unit); strip.closeAndJoin(); workers.cancel() }
    }

    @Test fun invalidOrOversizedChapterWindowsCannotReachLayoutOrMergeDifferentOwners() {
        val root = reader(0)
        for (chapters in listOf(emptyList(), listOf(root, root), List(4) { reader(it) }, listOf(reader(0, 2001)))) {
            try { SourceStripSnapshot(chapters); fail("Unbounded or duplicate window") } catch (_: IllegalArgumentException) { }
        }
        val wrongOwner = SourceImageReaderState(units[1], false, pageIds = root.pageIds, account = AccountScope("other", null))
        try { SourceStripSnapshot(listOf(root, wrongOwner)); fail("Mixed owner") } catch (_: IllegalArgumentException) { }
    }
}
