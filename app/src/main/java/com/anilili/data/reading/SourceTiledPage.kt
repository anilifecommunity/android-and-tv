package com.anilili.data.reading

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.extensions.MAX_SOURCE_IMAGE_BYTES
import com.anilili.data.extensions.requireSourceImageDimensions
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

internal fun sampledSourceRaster(width: Int, height: Int, maximumBytes: Int): SourceTileBounds {
    requireSourceImageDimensions(width, height)
    require(maximumBytes >= 4)
    var sample = 1
    val bounds = SourceTileBounds(0, 0, width, height, sample)
    // A byte-small panoramic bitmap can still exceed old hardware Canvas texture dimensions.
    while (sourceTilePixelBytes(bounds.copy(sample = sample)) > maximumBytes ||
        (width.toLong() + sample - 1) / sample > 2048 || (height.toLong() + sample - 1) / sample > 2048) sample *= 2
    return bounds.copy(sample = sample)
}

/** An immutable frame transfers its leases to the native view, which clears it before releasing it. */
internal class SourceTileFrame internal constructor(val tiles: List<Pair<SourceTileBounds, SourceBitmapLease>>) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() { if (closed.compareAndSet(false, true)) tiles.forEach { it.second.close() } }
    override fun toString() = "SourceTileFrame"
}

/** Pinned coarse-first page rendering with a native bounded raster fallback and explicit ownership. */
internal class SourceTiledPage private constructor(val width: Int, val height: Int, val previewSpec: SourceTileBounds,
    private val preview: SourceBitmapLease, private val decoder: SourceTileDecoder?, private val cache: SourceTileCache?,
    private val detailBytes: Int, val contentSha256: String? = null, private val owner: SourceTiledPage? = null) {
    val pyramid = SourceTilePyramid(width, height, 256)
    private val closed = AtomicBoolean(false)
    private val references: AtomicInteger = owner?.references ?: AtomicInteger(1)

    fun isRetired(): Boolean = references.get() == 0

    /** The strip may retain live shared resources through an already retired view's handle. */
    fun retainShared(): SourceTiledPage? {
        val root = owner ?: this
        while (true) {
            val count = root.references.get()
            if (count == 0) return null
            check(count < 2000)
            if (root.references.compareAndSet(count, count + 1))
                return SourceTiledPage(width, height, previewSpec, preview, decoder, cache, detailBytes, contentSha256, root)
        }
    }

    suspend fun contentBounds(): SourceContentRect = withContext(Dispatchers.IO) {
        check(!closed.get()) { "Source page is closed" }
        preview.acquire().use { lease ->
            val bitmap = lease.bitmap
            val bounds = findSourceContentRect(bitmap.width, bitmap.height, bitmap::getPixel)
            currentCoroutineContext().ensureActive()
            bounds.originalCoordinates(bitmap.width, bitmap.height, width, height)
        }
    }

    fun wanted(viewport: SourceTileViewport): List<SourceTileBounds> {
        check(!closed.get()) { "Source page is closed" }
        if (cache == null || detailBytes < 4) return emptyList()
        return viewport.tiles(pyramid, detailBytes).filter { it.sample < previewSpec.sample }
    }

    suspend fun refine(spec: SourceTileBounds) {
        check(!closed.get()) { "Source page is closed" }
        cache?.acquire(spec)?.close()
    }

    suspend fun frame(specs: List<SourceTileBounds>): SourceTileFrame {
        check(!closed.get()) { "Source page is closed" }
        val base = preview.acquire()
        var details = emptyList<Pair<SourceTileBounds, SourceBitmapLease>>()
        try {
            details = cache?.snapshot(specs).orEmpty()
            return SourceTileFrame((listOf(previewSpec to base) + details).sortedByDescending { it.first.sample })
        } catch (error: Throwable) { base.close(); details.forEach { it.second.close() }; throw error }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        if (closed.compareAndSet(false, true) && (owner ?: this@SourceTiledPage).references.decrementAndGet() == 0) {
            try { cache?.close() } finally { try { preview.close() } finally { decoder?.close() } }
        }
    }

    override fun toString() = "SourceTiledPage"

    companion object {
        /** Takes the staging lease, including all failure and cancellation paths. */
        suspend fun open(image: SourceImageFile, maximumBytes: Int,
            openRegion: (suspend (SourceImageFile) -> SourceTileDecoder?)? = null): SourceTiledPage {
            var bitmap: Bitmap? = null
            var preview: SourceBitmapLease? = null
            var decoder: SourceTileDecoder? = null
            var prepared: SourceTiledPage? = null
            try {
                require(maximumBytes in 4..MAX_SOURCE_TILE_PAGE_BYTES)
                requireSourceImageDimensions(image.width, image.height)
                val result = withContext(Dispatchers.IO) {
                    require(image.file.length() in 1..MAX_SOURCE_IMAGE_BYTES.toLong())
                    val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(image.file.path, header)
                    require(header.outWidth == image.width && header.outHeight == image.height)
                    val full = sampledSourceRaster(image.width, image.height, maximumBytes)
                    val sample = full.sample
                    val raster = BitmapFactory.decodeFile(image.file.path, BitmapFactory.Options().apply {
                        inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
                    }) ?: throw IOException("Unsupported source image")
                    bitmap = raster
                    check(raster.allocationByteCount <= maximumBytes)
                    // Resolve the default here to avoid Kotlin's suspend-default lowering bug.
                    decoder = try { if (openRegion == null) SourceTileDecoder.open(image) else openRegion(image) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    if (decoder == null) image.close()
                    var base = full
                    if (decoder != null) {
                        base = SourceTilePyramid(image.width, image.height, 256).baseTile.let { it.copy(sample = maxOf(it.sample, full.sample)) }
                        while (sourceTilePixelBytes(base) > maxOf(4, maximumBytes / 4)) base = base.copy(sample = base.sample * 2)
                        val targetWidth = ((image.width.toLong() + base.sample - 1) / base.sample).toInt()
                        val targetHeight = ((image.height.toLong() + base.sample - 1) / base.sample).toInt()
                        if (targetWidth < raster.width || targetHeight < raster.height) {
                            val reduced = Bitmap.createScaledBitmap(raster, targetWidth, targetHeight, true)
                            bitmap = reduced
                            if (reduced !== raster) raster.recycle()
                        }
                    }
                    val owned = SourceBitmapLease.own(requireNotNull(bitmap))
                    preview = owned
                    val remaining = maximumBytes - owned.bytes
                    val region = decoder
                    val tiles = if (region != null && remaining >= 4) SourceTileCache(remaining) { spec ->
                        region.decode(spec.left, spec.top, spec.right - spec.left, spec.bottom - spec.top, spec.sample)
                    } else null
                    SourceTiledPage(image.width, image.height, base, owned, region, tiles, remaining, image.contentSha256).also { prepared = it }
                }
                currentCoroutineContext().ensureActive()
                return result
            } catch (error: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    val page = prepared
                    if (page != null) page.close()
                    else {
                        try { if (preview != null) preview?.close() else bitmap?.recycle() }
                        finally { try { decoder?.close() } finally { image.close() } }
                    }
                }
                if (error is CancellationException || error is Error) throw error
                throw IOException("Source page could not be opened")
            }
        }
    }
}
