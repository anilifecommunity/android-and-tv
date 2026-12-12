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
