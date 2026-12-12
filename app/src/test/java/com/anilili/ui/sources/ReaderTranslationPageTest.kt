package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.model.*
import com.anilili.data.reading.*
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ReaderTranslationPageTest {
    @Test fun changedOrUnverifiedReloadClosesItsLeaseAndMatchingBytesTransferOwnership() {
        var releases = 0
        val files = mutableListOf<java.io.File>()
        fun image(revision: String?) = SourceImageFile(Files.createTempFile("translation-fixture", ".image").toFile().also(files::add),
            1, 1, contentSha256 = revision, release = { releases++ })
        try {
            for (revision in listOf(null, "b".repeat(64))) {
                val file = image(revision)
                try { readingTranslationImage(file, "a".repeat(64)); fail("Wrong image published") }
                catch (error: ReadingTranslationException) { assertEquals("image_revision_changed", error.code) }
                assertFalse(file.file.exists()); file.close()
            }
            assertEquals(2, releases)
            val file = image("a".repeat(64))
            assertSame(file, readingTranslationImage(file, "a".repeat(64)))
            assertTrue(file.file.exists()); assertEquals(2, releases)
            file.close(); assertEquals(3, releases)
        } finally { files.forEach { it.delete() } }
    }
    private val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
    private val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private fun reader(chapter: String, count: Int = 1) = SourceImageReaderState(SourceMediaUnit("profile", "a".repeat(64), media, chapter,
        "private-$chapter", "Chapter $chapter", chapter, null, null, null, null, null, null, null), false,
        pageIds = List(count) { "image-sha256-" + it.toString(16).padStart(64, '0') }, account = AccountScope("profile", null))

    @Test fun visibleChapterResultsBindBothPagesToActualScaleAndRejectChangedBytesOrOtherOwners() = runBlocking<Unit> {
        val owner = reader("1", 3); val foreign = reader("1", 3)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val results = mutableMapOf<Int, ReaderPageTranslation>()
        val queue = ReaderChapterTranslationQueue(scope, owner, { index ->
            val page = ReaderTranslationPage(owner, owner, index, null, "a".repeat(64))
            ReaderPageTranslation(page, ReadingPageTranslationKey(page.pageId, "ja", "en", ReadingTranslationEngine.OFFLINE,
                ReadingOnlineTranslationProvider.GOOGLE, null), ReadingPageTranslationResult(100, 100, emptyList())).also { results[index] = it }
        }, {})
        try {
            queue.start(0); withTimeout(5000) { queue.state.first { !it.running } }
            val visible = (0..2).map { ReaderTranslationPage(owner, owner, it, null, "a".repeat(64), 2.0) }
            val selected = readerVisibleTranslations(visible, queue, null)
            assertEquals(listOf(0, 1), selected.map { it.page.page }); assertTrue(selected.all { it.page.displayScale == 2.0 })
            assertSame(results[0]!!.result, selected[0].result); assertSame(results[1]!!.result, selected[1].result)
            assertTrue(readerVisibleTranslations(listOf(ReaderTranslationPage(owner, owner, 0, null, "b".repeat(64))), queue, null).isEmpty())
            assertTrue(readerVisibleTranslations(listOf(ReaderTranslationPage(foreign, foreign, 0, null, "a".repeat(64))), queue, results[0]).isEmpty())
            val manual = ReaderPageTranslation(visible[0], results[0]!!.key, ReadingPageTranslationResult(100, 100, emptyList()))
            assertSame(manual.result, readerVisibleTranslations(visible, queue, manual).first().result)
            queue.releaseResults(); assertTrue(readerVisibleTranslations(visible, queue, null).isEmpty())
            assertSame(manual.result, readerVisibleTranslations(visible, null, manual).single().result)
        } finally { queue.close(); scope.cancel() }
    }

    @Test fun selectionUsesChapterScopedIdentitiesAndRejectsForeignOrRetiredOwnersBeforeResources() = runBlocking<Unit> {
        val root = reader("1"); val other = reader("2")
        val first = ReaderTranslationPage(root, root, 0, null, "a".repeat(64))
        val foreign = ReaderTranslationPage(root, other, 0, null, "a".repeat(64))
        assertTrue(IMAGE_PAGE_ID.matches(first.pageId)); assertNotEquals(first.pageId, foreign.pageId)
        assertNotEquals(first.pageId, ReaderTranslationPage(root, root, 0, null, "b".repeat(64)).pageId)
        try { ReaderTranslationPage(root, root, 0, null, "private-path"); fail("Unverified revision accepted") }
        catch (_: IllegalArgumentException) { }
        try { foreign.verify(); fail("Foreign chapter reached resource/account access") }
        catch (error: IllegalStateException) { assertEquals("Reading page retired", error.message) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val strip = SourceImageStrip(root, scope, load = { error("No adjacent load") }, flush = {}, verify = {})
        root.strip = strip
        try {
            strip.closeAndJoin()
            try { first.verify(); fail("Retired strip reached account access") }
            catch (error: IllegalStateException) { assertEquals("Reading page retired", error.message) }
        } finally { strip.closeAndJoin(); scope.cancel() }
        try { ReaderTranslationPage(root, root, 1, null, "a".repeat(64)); fail("Invalid page selected") }
        catch (_: IllegalArgumentException) { }
    }
}
