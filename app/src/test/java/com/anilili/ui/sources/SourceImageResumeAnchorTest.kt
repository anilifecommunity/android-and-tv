package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.PhysicalProgressOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SourceImageResumeAnchorTest {
    private val source = MediaSourceRef("kotatsu", "repository", "source", "title", IdentityProvenance("fixture"))
    private val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private val account = AccountScope("viewer", null)
    private val origin = PhysicalProgressOrigin(account, 7)
    private val ids = listOf("page-one", "page-two", "page-three")
    private fun unit(id: String = "chapter", profile: String = "viewer", locator: String = "private:chapter", config: String = "a".repeat(64)) =
        SourceMediaUnit(profile, config, media, id, locator, "Chapter", "1", null, null, null, null, null, null, null)
    private fun reader(unit: SourceMediaUnit = unit(), preview: Boolean = true, privateSession: Boolean = true,
        pages: List<String> = ids, account: AccountScope? = this.account, origin: PhysicalProgressOrigin? = this.origin) =
        SourceImageReaderState(unit, preview, pageIds = pages, account = account, origin = origin, privateSession = privateSession)

    @Test fun originalPreviewAndPrivateViewportSurviveResourceRetirementAndPageReordering() = runBlocking<Unit> {
        val original = reader()
        val retained = SourceImageResumeAnchor.capture(original, 1, 0.73)
        original.closeAndJoin()
        assertEquals(2 to 0.73, retained.resolve(unit(), account, listOf(ids[2], ids[0], ids[1])))
        assertSame(origin, retained.origin); assertSame(account, retained.account)
        assertTrue(retained.preview); assertTrue(retained.privateSession)
        assertFalse(retained.toString().contains("private:chapter"))
    }

    @Test fun missingDuplicateAndDifferentChapterProfileConfigOrAccountNeverFallBackToPageZero() {
        val retained = SourceImageResumeAnchor.capture(reader(), 1, 0.73)
        assertTrue(runCatching { retained.resolve(unit(), account, listOf(ids[0], ids[2])) }.isFailure)
        assertTrue(runCatching { retained.resolve(unit(), account, listOf(ids[1], ids[1])) }.isFailure)
        listOf(unit(id = "other"), unit(profile = "other"), unit(locator = "other:chapter"), unit(config = "b".repeat(64))).forEach {
            assertTrue(runCatching { retained.resolve(it, account, ids) }.isFailure)
        }
        assertTrue(runCatching { retained.resolve(unit(), AccountScope("other", null), ids) }.isFailure)
        assertTrue(runCatching { SourceImageResumeAnchor.capture(reader(origin = null), 1, 0.5) }.isFailure)
        assertTrue(runCatching { SourceImageResumeAnchor.capture(reader(origin = PhysicalProgressOrigin(AccountScope("other", null), 7)), 1, 0.5) }.isFailure)
        assertTrue(runCatching { SourceImageResumeAnchor.capture(reader(pages = listOf("same", "same")), 0, 0.5) }.isFailure)
        assertTrue(runCatching { SourceImageResumeAnchor.capture(reader(), 1, Double.NaN) }.isFailure)
    }
}
