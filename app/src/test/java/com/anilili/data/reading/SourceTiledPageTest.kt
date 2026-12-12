package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceImageFile
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceTiledPageTest {
    private val stripKey = "image-sha256-" + "a".repeat(64)
    @Test fun sharedRenderHandlesRetainTheExactEncodedRevisionAfterRasterFileRelease() = runBlocking<Unit> {
        val staged = image {}
        val revision = "c".repeat(64)
        val image = SourceImageFile(staged.file, staged.width, staged.height, deleteOnClose = false,
            contentSha256 = revision, release = staged::close)
        val page = SourceTiledPage.open(image, 1024, openRegion = { null })
        try {
            assertEquals(revision, page.contentSha256)
            val shared = requireNotNull(page.retainShared())
            page.close()
            try { assertEquals(revision, shared.contentSha256); shared.frame(emptyList()).close() }
            finally { shared.close() }
        } finally { page.close(); staged.close() }
    }
    @Test fun chapterKeysCannotReuseAnotherChaptersLiveDecoderAtTheSameFlatPosition() = runBlocking<Unit> {
        val opened = mutableListOf<String>()
        val pool = SourceStripPages { key ->
            opened += key
            SourceTiledPage.open(image {}, 1024, openRegion = { null })
        }
        val secondKey = "image-sha256-" + "b".repeat(64)
        val first = pool.acquire(stripKey)
        val second = pool.acquire(secondKey)
        val again = pool.acquire(stripKey)
        try {
            assertEquals(listOf(stripKey, secondKey), opened)
            val a = first.frame(emptyList()); val b = second.frame(emptyList()); val c = again.frame(emptyList())
            try {
                assertSame(a.tiles.single().second.bitmap, c.tiles.single().second.bitmap)
                assertNotSame(a.tiles.single().second.bitmap, b.tiles.single().second.bitmap)
            } finally { a.close(); b.close(); c.close() }
            try { pool.acquire("0"); fail("Unscoped strip key") } catch (_: IllegalArgumentException) { }
            assertEquals(2, opened.size)
        } finally { first.close(); second.close(); again.close(); pool.close() }
    }
    @Test fun stripBandsShareOnePageUntilTheLastViewClosesAndNeverResurrectRetiredResources() = runBlocking<Unit> {
        var opens = 0; var releases = 0
        val pool = SourceStripPages {
            opens++
            SourceTiledPage.open(image { releases++ }, 1024, openRegion = { null })
        }
        val first = pool.acquire(stripKey)
        val second = pool.acquire(stripKey)
        assertEquals(1, opens)
        first.close()
        val third = pool.acquire(stripKey)
        val bitmap = second.frame(emptyList()).use { it.tiles.single().second.bitmap }
        assertEquals(1, opens); assertFalse(bitmap.isRecycled)
        second.close(); assertFalse(bitmap.isRecycled)
        third.close(); assertTrue(bitmap.isRecycled)
        assertNull(first.retainShared())
        val fresh = pool.acquire(stripKey)
        assertEquals(2, opens)
        pool.close()
        try { pool.acquire(stripKey); fail("Closed strip acquired a page") } catch (_: IllegalStateException) { }
        fresh.close(); fresh.close()
        assertEquals(2, releases)
    }

    @Test fun retiringTheStripWhileItsPageIsOpeningClosesTheUnclaimedSharedPage() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        var bitmap: android.graphics.Bitmap? = null
        val pool = SourceStripPages {
            val page = SourceTiledPage.open(image {}, 1024, openRegion = { null })
            page.frame(emptyList()).use { bitmap = it.tiles.single().second.bitmap }
            withContext(NonCancellable) { started.complete(Unit); gate.await() }
            page
        }
        val opening = async {
            try { pool.acquire(stripKey); fail("Retired strip published its page") } catch (_: IllegalStateException) { }
        }
        withTimeout(5000) { started.await() }
        pool.close(); gate.complete(Unit)
        withTimeout(5000) { opening.join() }
        assertTrue(requireNotNull(bitmap).isRecycled)
    }
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
    @Before fun strictImages() { ShadowBitmapFactory.setAllowInvalidImageData(false) }
    private fun image(bytes: ByteArray = png, released: () -> Unit): SourceImageFile {
        val file = File.createTempFile("tile-", ".image", RuntimeEnvironment.getApplication().cacheDir)
        file.writeBytes(bytes)
        return SourceImageFile(file, 1, 1, release = released)
    }

    @Test fun previewDoesNotNeedDuplicateDetailAndFramesSurvivePageClosure() = runBlocking<Unit> {
        var releases = 0
        val image = image { releases++ }
        val page = SourceTiledPage.open(image, 1024)
        val wanted = page.wanted(SourceTileViewport(1, 1, 100, 100, 1.0))
        assertTrue(wanted.isEmpty())
        val frame = page.frame(wanted)
        val bitmap = frame.tiles.single().second.bitmap
        try {
            page.close()
            assertEquals(1, releases); assertFalse(image.file.exists())
            assertFalse(bitmap.isRecycled)
        } finally { frame.close(); page.close() }
        assertTrue(bitmap.isRecycled)
    }

    @Test fun unavailableRegionDecodingUsesBoundedRasterAndReleasesItsFile() = runBlocking<Unit> {
        var releases = 0
        val image = image { releases++ }
        val page = SourceTiledPage.open(image, 4, openRegion = { null })
        try {
            assertEquals(1, releases); assertFalse(image.file.exists())
            page.frame(emptyList()).use { frame ->
                assertEquals(1, frame.tiles.size)
                assertTrue(frame.tiles.single().second.bytes <= 4)
            }
        } finally { page.close() }
    }

    @Test fun malformedImageOrBudgetCannotLeaveStagingOrAnOpenPermit() = runBlocking<Unit> {
        for ((bytes, budget) in listOf(byteArrayOf(1, 2, 3) to 1024, png to 0, png to Int.MAX_VALUE)) {
            var releases = 0
            val image = image(bytes) { releases++ }
            try { SourceTiledPage.open(image, budget); fail("Invalid page opened") } catch (_: IOException) { }
            assertEquals(1, releases); assertFalse(image.file.exists())
        }
    }

    @Test fun cancellationDuringOpeningCannotPublishOrRetainAStagingLease() = runBlocking<Unit> {
        var releases = 0
        val image = image { releases++ }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val opening = async {
            SourceTiledPage.open(image, 1024, openRegion = {
                withContext(NonCancellable) { started.complete(Unit); gate.await(); null }
            })
        }
        withTimeout(5000) { started.await() }
        opening.cancel(); gate.complete(Unit)
        withTimeout(5000) { opening.join() }
        assertEquals(1, releases); assertFalse(image.file.exists())
    }
}
