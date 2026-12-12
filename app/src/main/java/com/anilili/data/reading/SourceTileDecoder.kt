package com.anilili.data.reading

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import com.anilili.data.extensions.SourceImageFile
import java.io.IOException
import kotlinx.coroutines.*

internal const val MAX_SOURCE_TILE_PIXELS = 1_048_576L
internal data class SourceTileBounds(val left: Int, val top: Int, val right: Int, val bottom: Int, val sample: Int)

internal fun sourceTileBounds(x: Int, y: Int, width: Int, height: Int, pageWidth: Int, pageHeight: Int, sample: Int): SourceTileBounds? {
    if (width <= 0 || height <= 0 || pageWidth <= 0 || pageHeight <= 0 || sample <= 0 || sample and (sample - 1) != 0) return null
    val left = maxOf(0L, x.toLong()); val top = maxOf(0L, y.toLong())
    val right = minOf(pageWidth.toLong(), x.toLong() + width); val bottom = minOf(pageHeight.toLong(), y.toLong() + height)
    if (left >= right || top >= bottom) return null
    val pixels = ((right - left + sample - 1) / sample) * ((bottom - top + sample - 1) / sample)
    if (pixels > MAX_SOURCE_TILE_PIXELS) return null
    return SourceTileBounds(left.toInt(), top.toInt(), right.toInt(), bottom.toInt(), sample)
}

/** Adapted pinned predecessor TileBridge: native bitmaps replace the Flutter channel/RGBA copy. */
@Suppress("DEPRECATION") // The file overload keeps the existing API22 floor.
internal class SourceTileDecoder private constructor(private val image: SourceImageFile, private val decoder: BitmapRegionDecoder) {
    private val lock = Any()
    private var closed = false
    val width get() = image.width
    val height get() = image.height

    suspend fun decode(x: Int, y: Int, width: Int, height: Int, sample: Int): Bitmap? {
        val bounds = sourceTileBounds(x, y, width, height, this.width, this.height, sample) ?: return null
        var bitmap: Bitmap? = null
        try {
            return withContext(Dispatchers.IO) { synchronized(lock) {
                check(!closed) { "Source page is closed" }
                val result = try { decoder.decodeRegion(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom), BitmapFactory.Options().apply {
                    inSampleSize = bounds.sample; inPreferredConfig = Bitmap.Config.ARGB_8888
                }) } catch (_: Exception) { null }
                if (result != null && result.byteCount.toLong() > MAX_SOURCE_TILE_PIXELS * 4) {
                    result.recycle(); null
                } else { bitmap = result; result }
            } }
        } catch (cancelled: CancellationException) { bitmap?.recycle(); throw cancelled }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) { synchronized(lock) {
        if (!closed) { closed = true; try { decoder.recycle() } finally { image.close() } }
    }
    }

    companion object {
        suspend fun open(image: SourceImageFile): SourceTileDecoder {
            var decoder: BitmapRegionDecoder? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val opened = BitmapRegionDecoder.newInstance(image.file.path, false) ?: throw IOException("Unsupported source page")
                    decoder = opened
                    check(opened.width == image.width && opened.height == image.height)
                    SourceTileDecoder(image, opened)
                }
                currentCoroutineContext().ensureActive()
                return result
            } catch (cancelled: CancellationException) { decoder?.recycle(); image.close(); throw cancelled }
            catch (_: Exception) { decoder?.recycle(); image.close(); throw IOException("Source page could not be opened") }
        }
    }
}
