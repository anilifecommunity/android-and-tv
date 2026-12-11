package com.anilili.data.reading

import com.anilili.data.device.imageMemoryCacheBytes
import kotlin.math.ceil
import kotlin.math.floor

internal const val MAX_SOURCE_TILE_PAGE_BYTES = 32 * 1024 * 1024

/** Reader-only allowance; the existing app-wide image cache is never enlarged. */
internal fun sourceTileMemoryBudget(heap: Long, isTv: Boolean, conservative: Boolean, width: Int, height: Int, slots: Int = 1): Int {
    require(slots in 1..2)
    if (heap <= 0 || width <= 0 || height <= 0) return 0
    val ceiling = minOf(MAX_SOURCE_TILE_PAGE_BYTES, imageMemoryCacheBytes(heap, isTv, conservative)) / slots
    // Power-of-two sampling can decode up to four physical viewports; the existing RAM policy still caps it.
    val windowPixels = minOf(width.toLong() * height, ceiling.toLong() / 16 + 1)
    return minOf(ceiling.toLong(), windowPixels * 16).toInt()
}

/** Native physical-pixel adaptation of the pinned tiled page's visible source band and sampling. */
internal class SourceTileViewport(val imageWidth: Int, val imageHeight: Int, val width: Int, val height: Int,
    val scale: Double, left: Double = 0.0, top: Double = 0.0) {
    init {
        require(imageWidth > 0 && imageHeight > 0 && width > 0 && height > 0)
        require(scale.isFinite() && scale > 0 && (imageWidth * scale).isFinite() && (imageHeight * scale).isFinite())
        require(left.isFinite() && top.isFinite())
    }
    val maxLeft = maxOf(0.0, imageWidth - width / scale)
    val maxTop = maxOf(0.0, imageHeight - height / scale)
    val left = left.coerceIn(0.0, maxLeft)
    val top = top.coerceIn(0.0, maxTop)
    val right = minOf(imageWidth.toDouble(), this.left + width / scale)
    val bottom = minOf(imageHeight.toDouble(), this.top + height / scale)
    val screenLeft = maxOf(0.0, (width - imageWidth * scale) / 2)
    val screenTop = maxOf(0.0, (height - imageHeight * scale) / 2)

    fun shift(screenDx: Double, screenDy: Double): SourceTileViewport {
        require(screenDx.isFinite() && screenDy.isFinite())
        return SourceTileViewport(imageWidth, imageHeight, width, height, scale, left - screenDx / scale, top - screenDy / scale)
    }

    fun rescale(next: Double, focusX: Double, focusY: Double): SourceTileViewport {
        require(focusX.isFinite() && focusY.isFinite())
        val target = SourceTileViewport(imageWidth, imageHeight, width, height, next)
        val imageX = left + (focusX - screenLeft) / scale
        val imageY = top + (focusY - screenTop) / scale
        return SourceTileViewport(imageWidth, imageHeight, width, height, next,
            imageX - (focusX - target.screenLeft) / next, imageY - (focusY - target.screenTop) / next)
    }

    /** Coarsen only when the visible working set exceeds its allowance; never allocate a giant tile list. */
    fun tiles(pyramid: SourceTilePyramid, budgetBytes: Int): List<SourceTileBounds> {
        require(pyramid.imageWidth == imageWidth && pyramid.imageHeight == imageHeight && budgetBytes >= 4)
        if (right <= left || bottom <= top) return emptyList()
        var sample = pyramid.sampleFor(scale)
        while (true) {
            val span = pyramid.tileSize.toLong() * sample
            val columns = (ceil(right / span) - floor(left / span)).toLong()
            val rows = (ceil(bottom / span) - floor(top / span)).toLong()
            if (columns * rows <= 4096) {
                val tiles = pyramid.tilesFor(left, top, right, bottom, sample)
                if (tiles.sumOf(::sourceTilePixelBytes) <= budgetBytes) return tiles
            }
            require(sample <= (1 shl 29)) { "Viewport exceeds its tile allowance" }
            sample *= 2
        }
    }
}

internal fun sourceTilePixelBytes(tile: SourceTileBounds): Long =
    ((tile.right.toLong() - tile.left + tile.sample - 1) / tile.sample) *
        ((tile.bottom.toLong() - tile.top + tile.sample - 1) / tile.sample) * 4
