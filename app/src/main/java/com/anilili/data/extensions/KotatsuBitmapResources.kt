package com.anilili.data.extensions

import android.graphics.Bitmap as AndroidBitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect as AndroidRect
import java.io.ByteArrayOutputStream
import java.io.Closeable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect

/** Standard bounded drawing only; provider algorithms stay in the reviewed parser library. */
internal class KotatsuBitmapResources(private val owner: NativePrivateAccess,
    private val maxImagePixels: Long = 4_000_000) : Closeable {
    private class Scope
    private val currentScope = ThreadLocal<Scope?>()
    private val lock = Any()
    private val members = mutableSetOf<OwnedBitmap>()
    private var claimedPixels = 0L
    private var claimedImages = 0
    private var closed = false
    init { require(maxImagePixels in 1..4_000_000); owner.onClose(this) }

    private inner class OwnedBitmap(val image: AndroidBitmap, val scope: Scope?) : Bitmap {
        override val width: Int get() = synchronized(lock) { current(); image.width }
        override val height: Int get() = synchronized(lock) { current(); image.height }
        private fun current() { owner.requireCurrent(); check(!closed && this in members && !image.isRecycled) { "Source bitmap ended" } }
        override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = synchronized(lock) {
            current()
            val from = owned(sourceBitmap)
            fun rect(value: Rect) = AndroidRect(value.left, value.top, value.right, value.bottom).also {
                require(value.right.toLong() - value.left in 1..Int.MAX_VALUE.toLong()
                    && value.bottom.toLong() - value.top in 1..Int.MAX_VALUE.toLong()) { "Invalid source image rectangle" }
            }
            Canvas(image).drawBitmap(from.image, rect(src), rect(dst), Paint(Paint.FILTER_BITMAP_FLAG))
            owner.requireCurrent()
        }
    }

    fun create(width: Int, height: Int): Bitmap = allocate(width, height) {
        AndroidBitmap.createBitmap(width, height, AndroidBitmap.Config.ARGB_8888)
    }

    private fun allocate(width: Int, height: Int, produce: () -> AndroidBitmap): OwnedBitmap {
        requireSourceImageDimensions(width, height)
        val pixels = width.toLong() * height
        synchronized(lock) {
            owner.requireCurrent(); check(!closed)
            require(pixels <= maxImagePixels && claimedPixels + pixels <= maxImagePixels * 2 && claimedImages < 16) { "Source bitmap memory limit" }
            claimedPixels += pixels
            claimedImages++
        }
        var image: AndroidBitmap? = null
        try {
            image = produce()
            require(image.width == width && image.height == height && image.isMutable)
            val wrapped = OwnedBitmap(image, currentScope.get())
            synchronized(lock) { owner.requireCurrent(); check(!closed); members += wrapped }
            return wrapped
        } catch (failure: Throwable) {
            try { image?.recycle() } finally { synchronized(lock) { claimedPixels -= pixels; claimedImages-- } }
            throw failure
        }
    }

    private fun owned(bitmap: Bitmap): OwnedBitmap {
        val result = bitmap as? KotatsuBitmapResources.OwnedBitmap ?: error("Foreign source bitmap")
        check(result in members && !closed && !result.image.isRecycled) { "Source bitmap ended or belongs to another context" }
        return result
    }

    fun redraw(response: Response, transform: (Bitmap) -> Bitmap): Response = response.use {
        owner.requireCurrent()
        require(response.body.contentLength() <= MAX_SOURCE_IMAGE_BYTES) { "Source image byte limit" }
        val encoded = response.body.byteStream().use { input ->
            val output = LimitedOutput()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                owner.requireCurrent()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        val scope = Scope()
        val previous = currentScope.get()
        currentScope.set(scope)
        try {
            val input = allocate(bounds.outWidth, bounds.outHeight) {
                requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size,
                    BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = AndroidBitmap.Config.ARGB_8888 }))
            }
            val transformed = transform(input)
            val output = synchronized(lock) {
                owner.requireCurrent()
                val result = owned(transformed)
                LimitedOutput().also { check(result.image.compress(AndroidBitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
            }
            owner.requireCurrent()
            response.newBuilder().removeHeader("Content-Length").removeHeader("Content-Encoding")
                .header("Content-Type", "image/png").body(output.toResponseBody("image/png".toMediaType())).build()
        } finally {
            currentScope.set(previous)
            dispose(synchronized(lock) { members.filter { it.scope === scope } })
        }
    }

    private fun dispose(bitmaps: List<OwnedBitmap>) {
        var failure: Throwable? = null
        bitmaps.forEach { bitmap ->
            try { synchronized(lock) {
                if (members.remove(bitmap)) {
                    val pixels = bitmap.image.width.toLong() * bitmap.image.height
                    try { bitmap.image.recycle() } finally { claimedPixels -= pixels; claimedImages-- }
                }
            } } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) }
        }
        failure?.let { throw it }
    }

    override fun close() {
        val bitmaps = synchronized(lock) { closed = true; members.toList() }
        try { dispose(bitmaps) } finally { owner.release(this) }
    }

    private class LimitedOutput : ByteArrayOutputStream() {
        override fun write(value: Int) {
            require(count < MAX_SOURCE_IMAGE_BYTES) { "Source image byte limit" }; super.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            require(length >= 0 && count.toLong() + length <= MAX_SOURCE_IMAGE_BYTES) { "Source image byte limit" }
            super.write(bytes, offset, length)
        }
    }
}
