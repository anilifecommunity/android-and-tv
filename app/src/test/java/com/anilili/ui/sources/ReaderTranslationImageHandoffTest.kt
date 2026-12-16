package com.anilili.ui.sources

import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.reading.*
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReaderTranslationImageHandoffTest {
    @Test fun chapterConsentIsCheckedBeforeAnyAccountSourceImageOrSdkAccess() = runBlocking<Unit> {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
        val owner = SourceImageReaderState(SourceMediaUnit("profile", "a".repeat(64), media, "1", "private", "Chapter", "1",
            null, null, null, null, null, null, null), false, pageIds = listOf("image-sha256-" + "a".repeat(64)))
        val key = ReadingPageTranslationKey(owner.pageIds.single(), "ja", "en", ReadingTranslationEngine.ONLINE, ReadingOnlineTranslationProvider.GOOGLE, null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(scope)
        try {
            try { translateReaderChapterPage(owner, owner, 0, key, service, false, true); fail("Recognition without consent") }
            catch (error: ReadingTranslationException) { assertEquals("recognition_consent_required", error.code) }
            try { translateReaderChapterPage(owner, owner, 0, key, service, true, false); fail("Online chapter without consent") }
            catch (error: ReadingTranslationException) { assertEquals("online_consent_required", error.code) }
        } finally { service.close(); scope.cancel() }
    }
    private fun image(releases: AtomicInteger) = SourceImageFile(Files.createTempFile("translation-handoff", ".image").toFile(),
        1, 1, contentSha256 = "a".repeat(64), release = { releases.incrementAndGet() })

    @Test fun unusedCachedOrRetiredInputClosesOnceAndCannotBeTakenLater() = runBlocking<Unit> {
        val releases = AtomicInteger(); val file = image(releases)
        val input = ReaderTranslationImageHandoff(file) { error("Retired source reloaded") }
        input.close(); input.close()
        assertFalse(file.file.exists()); assertEquals(1, releases.get())
        try { input.load(); fail("Closed input transferred") } catch (_: CancellationException) { }
    }

    @Test fun nativeOwnershipSurvivesTheAwaiterAndFallbackGetsAnIndependentLease() = runBlocking<Unit> {
        val releases = AtomicInteger(); val first = image(releases); val second = image(releases)
        var reloads = 0
        val input = ReaderTranslationImageHandoff(first) { reloads++; second }
        try {
            assertSame(first, input.load()); input.close(); assertTrue(first.file.exists()); assertEquals(0, releases.get())
            first.close()
            assertSame(second, input.load()); assertEquals(1, reloads); assertTrue(second.file.exists())
            second.close(); assertEquals(2, releases.get())
        } finally { input.close(); first.close(); second.close() }
    }

    @Test fun aCancelledChildCannotClaimAStillUntransferredImage() = runBlocking<Unit> {
        val releases = AtomicInteger(); val file = image(releases)
        val input = ReaderTranslationImageHandoff(file) { error("Cancelled reload") }
        try {
            val child = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                try { input.load(); fail("Cancelled child claimed input") } catch (_: CancellationException) { }
            }
            child.join(); input.close(); assertEquals(1, releases.get()); assertFalse(file.file.exists())
        } finally { input.close(); file.close() }
    }
}
