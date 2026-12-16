package com.anilili.data.reading

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.anilili.data.extensions.SourceImageFile
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReadingOcrInputTest {
    private fun image(released: () -> Unit): SourceImageFile {
        val file = File.createTempFile("ocr-input-", ".image", RuntimeEnvironment.getApplication().cacheDir)
        val bitmap = Bitmap.createBitmap(512, 2048, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            Canvas(bitmap).drawRect(0f, 0f, 256f, 2048f, Paint().apply { color = Color.RED })
            Canvas(bitmap).drawRect(0f, 0f, 512f, 256f, Paint().apply { color = Color.GREEN })
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        return SourceImageFile(file, 512, 2048, release = released)
    }

    @Test fun actualRegionAndFallbackKeepTheCropCoordinatesMemoryCapAndOwnedFileLifetime() = runBlocking<Unit> {
        val crop = SourceContentRect(0, 512, 256, 1536)
        for (fallback in listOf(false, true)) {
            var loads = 0; var releases = 0
            val files = mutableListOf<File>()
            val input = openReadingOcrInput(crop, load = {
                if (loads > 0) assertEquals(loads, releases)
                loads++; image { releases++ }.also { files += it.file }
            }, verify = {}, openRegion = { if (fallback) null else SourceTileDecoder.open(it) })
            val bitmap = input.bitmap
            try {
                assertEquals(if (fallback) 2 else 1, loads); assertEquals(loads, releases)
                assertTrue(files.none(File::exists)); assertFalse(bitmap.isRecycled)
                assertEquals(crop, input.crop); assertEquals(512, input.pageWidth); assertEquals(2048, input.pageHeight)
                assertTrue(bitmap.allocationByteCount <= 1024 * 1024)
                // Robolectric4.15's region shadow has geometry/lifetime only; raster graphics are native.
                if (fallback) {
                    assertEquals(Color.RED, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
                    assertEquals(Color.RED, bitmap.getPixel(1, 1))
                } else { assertEquals(256, bitmap.width); assertEquals(1024, bitmap.height) }
            } finally { input.close(); input.close() }
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test fun decoderOutputOverTheInputAllowanceUsesBoundedRasterRatherThanRelaxingTheLimit() = runBlocking<Unit> {
        var loads = 0; var releases = 0
        // The installed region shadow ignores inSampleSize, exercising an oversized decoder result.
        openReadingOcrInput(null, load = { loads++; image { releases++ } }, verify = {}).use { input ->
            assertEquals(2, loads); assertEquals(2, releases)
            assertTrue(input.bitmap.allocationByteCount <= 1024 * 1024)
        }
    }

    @Test fun invalidCropAndRetirementAfterDecodeCloseEveryFileAndNeverPublishAnInput() = runBlocking<Unit> {
        for (crop in listOf(SourceContentRect(-1, 0, 50, 50), SourceContentRect(0, 0, 513, 1))) {
            var released = 0
            try { openReadingOcrInput(crop, load = { image { released++ } }, verify = {}); fail("Escaping crop") }
            catch (_: IllegalArgumentException) { }
            assertEquals(1, released)
        }
        var released = 0; var checks = 0
        try {
            openReadingOcrInput(null, load = { image { released++ } }, verify = {
                if (++checks == 2) throw CancellationException("retired")
            })
            fail("Retired image published")
        } catch (_: CancellationException) { }
        assertEquals(1, released)
    }
}
