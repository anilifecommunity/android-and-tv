package com.anilili.data.reading

import android.app.Application
import android.graphics.Bitmap
import com.anilili.data.extensions.SourceImageFile
import java.io.File
import kotlinx.coroutines.runBlocking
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
class SourceCropBitmapTest {
    @Test fun nativePreviewCropUsesOriginalCoordinatesAndNeverChangesOrRetainsTheSourceFile() = runBlocking<Unit> {
        val file = File.createTempFile("crop-", ".image", RuntimeEnvironment.getApplication().cacheDir)
        val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(-1)
            for (y in 6 until 74) for (x in 8 until 72)
                bitmap.setPixel(x, y, -0x1000000 or ((200 + (x * 7 + y * 13) % 40) shl 16) or ((30 + x * 3 % 40) shl 8) or (30 + y * 5 % 40))
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val original = file.readBytes()
        var releases = 0
        val page = SourceTiledPage.open(SourceImageFile(file, 80, 80, deleteOnClose = false, release = { releases++ }),
            32 * 1024, openRegion = { null })
        try {
            assertEquals(SourceContentRect(7, 5, 73, 75), page.contentBounds())
            assertArrayEquals(original, file.readBytes())
            assertEquals(1, releases)
            page.frame(emptyList()).use { assertTrue(it.tiles.single().second.bytes <= 32 * 1024) }
        } finally { page.close(); file.delete() }
        assertEquals(1, releases)
        try { page.contentBounds(); fail("Closed bitmap inspected") } catch (_: IllegalStateException) { }
    }
}
