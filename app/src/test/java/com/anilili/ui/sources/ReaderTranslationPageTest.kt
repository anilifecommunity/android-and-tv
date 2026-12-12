package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.model.*
import com.anilili.data.reading.IMAGE_PAGE_ID
import com.anilili.data.reading.ReadingTranslationException
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.*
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
    private fun reader(chapter: String) = SourceImageReaderState(SourceMediaUnit("profile", "a".repeat(64), media, chapter,
        "private-$chapter", "Chapter $chapter", chapter, null, null, null, null, null, null, null), false,
        pageIds = listOf("image-sha256-" + "0".repeat(64)), account = AccountScope("profile", null))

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
