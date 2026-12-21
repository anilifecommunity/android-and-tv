package com.anilili.data.extensions

import android.content.SharedPreferences
import android.graphics.Bitmap as AndroidBitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.Closeable
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Standard Android drawing fixtures, no site/provider image algorithm or physical-device claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KotatsuBitmapResourcesTest {
    private class Owner : NativePrivateAccess {
        var active = true
        val resources = mutableSetOf<Closeable>()
        override fun runtimePreferences(name: String): SharedPreferences = error("No preference access for bitmap work")
        override fun requireCurrent() { check(active) }
        override fun onClose(resource: Closeable) { requireCurrent(); resources += resource }
        override fun release(resource: Closeable) { resources -= resource }
    }
    private fun response(): Response {
        val bitmap = AndroidBitmap.createBitmap(2, 2, AndroidBitmap.Config.ARGB_8888)
        val bytes = try { bitmap.eraseColor(Color.RED); ByteArrayOutputStream().also {
            check(bitmap.compress(AndroidBitmap.CompressFormat.PNG, 100, it))
        }.toByteArray() } finally { bitmap.recycle() }
        return Response.Builder().request(Request.Builder().url("https://images.example/fixture").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").header("Content-Encoding", "fixture-original")
            .body(bytes.toResponseBody("image/png".toMediaType())).build()
    }

    @Test fun redrawUsesBoundedOwnedImagesAndReleasesEveryCallbackAllocation() {
        val owner = Owner()
        KotatsuBitmapResources(owner, maxImagePixels = 4).use { pool ->
            var retained: Bitmap? = null
            repeat(6) {
                pool.redraw(response()) { original ->
                    pool.create(2, 2).also { result ->
                        result.drawBitmap(original, Rect(0, 0, 2, 2), Rect(0, 0, 2, 2)); retained = result
                    }
                }.use { result ->
                    assertNull(result.header("Content-Encoding"))
                    assertEquals("image/png", result.header("Content-Type"))
                    val bytes = result.body.bytes()
                    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    try { assertEquals(Color.RED, image.getPixel(1, 1)) } finally { image.recycle() }
                }
                assertTrue(runCatching { retained!!.width }.isFailure)
            }
        }
        assertTrue(owner.resources.isEmpty())
    }

    @Test fun foreignReturnedBuffersInvalidRectanglesAndMemoryOverrunsAreRejected() {
        val owner = Owner(); val otherOwner = Owner()
        KotatsuBitmapResources(owner, 4).use { pool ->
            KotatsuBitmapResources(otherOwner, 4).use { other ->
                val foreign = other.create(2, 2)
                assertTrue(runCatching { pool.redraw(response()) { foreign } }.isFailure)
                assertTrue(runCatching { pool.redraw(response()) { source ->
                    pool.create(2, 2).also { it.drawBitmap(source, Rect(2, 0, 0, 2), Rect(0, 0, 2, 2)) }
                } }.isFailure)
                val first = pool.create(2, 2); pool.create(2, 2)
                assertTrue(runCatching { pool.create(1, 1) }.isFailure)
                assertTrue(runCatching { pool.create(100000, 100000) }.isFailure)
                owner.active = false
                assertTrue(runCatching { first.width }.isFailure)
            }
        }
        assertTrue(owner.resources.isEmpty()); assertTrue(otherOwner.resources.isEmpty())
    }
}
