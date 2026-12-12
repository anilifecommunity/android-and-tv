package com.anilili.data.reading

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.anilili.data.extensions.SourceImageFile
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

internal class ReadingOcrInput(val bitmap: Bitmap, val pageWidth: Int, val pageHeight: Int, val crop: SourceContentRect) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    override fun close() { if (closed.compareAndSet(false, true)) bitmap.recycle() }
}

/** Prefer a readable native source crop; unsupported region formats use the existing bounded raster. */
internal suspend fun openReadingOcrInput(crop: SourceContentRect?, load: suspend () -> SourceImageFile,
    verify: suspend () -> Unit, openRegion: (suspend (SourceImageFile) -> SourceTileDecoder?)? = null): ReadingOcrInput {
    var bitmap: Bitmap? = null
    var prepared: ReadingOcrInput? = null
    try {
        val result = withContext(Dispatchers.IO) {
            verify()
            val image = load()
            val pageWidth = image.width; val pageHeight = image.height
            val bounds = crop ?: SourceContentRect(0, 0, pageWidth, pageHeight)
            try {
                require(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= pageWidth && bounds.bottom <= pageHeight && bounds.width > 0 && bounds.height > 0)
                val sample = sampledSourceRaster(bounds.width, bounds.height, 1024 * 1024).sample
                try {
                    val decoder = (if (openRegion == null) SourceTileDecoder.open(image) else openRegion(image))
                        ?: throw IOException("Unsupported OCR region")
                    try { bitmap = decoder.decode(bounds.left, bounds.top, bounds.width, bounds.height, sample)
                        ?: throw IOException("Unsupported OCR region")
                        if (requireNotNull(bitmap).allocationByteCount > 1024 * 1024) {
                            bitmap?.recycle(); bitmap = null
                            throw IOException("Unsupported OCR sampling")
                        }
                    }
                    finally { decoder.close() }
                } catch (_: IOException) {
                    image.close()
                    verify()
                    val fallback = load()
                    if (fallback.width != pageWidth || fallback.height != pageHeight) {
                        fallback.close(); throw ReadingTranslationException("image_read_failed")
                    }
                    val page = SourceTiledPage.open(fallback, 1024 * 1024, openRegion = { null })
                    try { page.frame(emptyList()).use { frame ->
                        val raster = frame.tiles.single().second.bitmap
                        val width = maxOf(1, (bounds.width.toLong() * raster.width / pageWidth).toInt())
                        val height = maxOf(1, (bounds.height.toLong() * raster.height / pageHeight).toInt())
                        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap = output
                        Canvas(output).apply {
                            scale(width.toFloat() / bounds.width, height.toFloat() / bounds.height)
                            translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                            drawBitmap(raster, null, RectF(0f, 0f, pageWidth.toFloat(), pageHeight.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
                        }
                    } } finally { page.close() }
                }
            } finally { image.close() }
            val pixels = bitmap ?: throw ReadingTranslationException("image_read_failed")
            check(pixels.allocationByteCount <= 1024 * 1024)
            verify()
            ReadingOcrInput(pixels, pageWidth, pageHeight, bounds).also { prepared = it }
        }
        currentCoroutineContext().ensureActive()
        return result
    } catch (error: Throwable) {
        if (prepared != null) prepared?.close() else bitmap?.recycle()
        throw error
    }
}
