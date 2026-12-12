package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.reading.IMAGE_PAGE_ID
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReaderTranslationPageTest {
    private val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
    private val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private fun reader(chapter: String) = SourceImageReaderState(SourceMediaUnit("profile", "a".repeat(64), media, chapter,
        "private-$chapter", "Chapter $chapter", chapter, null, null, null, null, null, null, null), false,
        pageIds = listOf("image-sha256-" + "0".repeat(64)), account = AccountScope("profile", null))

    @Test fun selectionUsesChapterScopedIdentitiesAndRejectsForeignOrRetiredOwnersBeforeResources() = runBlocking<Unit> {
        val root = reader("1"); val other = reader("2")
        val first = ReaderTranslationPage(root, root, 0, null)
        val foreign = ReaderTranslationPage(root, other, 0, null)
        assertTrue(IMAGE_PAGE_ID.matches(first.pageId)); assertNotEquals(first.pageId, foreign.pageId)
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
        try { ReaderTranslationPage(root, root, 1, null); fail("Invalid page selected") }
        catch (_: IllegalArgumentException) { }
    }
}
