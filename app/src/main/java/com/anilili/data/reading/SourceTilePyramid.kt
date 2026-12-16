package com.anilili.data.reading

import kotlin.math.ceil
import kotlin.math.floor

/** Pinned predecessor geometry, in full-image coordinates at every power-of-two level. */
internal class SourceTilePyramid(val imageWidth: Int, val imageHeight: Int, val tileSize: Int = 512) {
    init { require(imageWidth > 0 && imageHeight > 0 && tileSize in 64..1024) }
    val maxSample: Int = run {
        var sample = 1
        while (imageWidth.toDouble() / sample > tileSize || imageHeight.toDouble() / sample > tileSize) sample *= 2
        sample
    }
    val baseTile: SourceTileBounds = run {
        var sample = maxSample
        while (sample > 1) {
            val next = sample / 2
            val width = (imageWidth.toLong() + next - 1) / next
            val height = (imageHeight.toLong() + next - 1) / next
            if (width > tileSize || height > 4096 || width * height * 4 > 2 * 1024 * 1024) break
            sample = next
        }
        SourceTileBounds(0, 0, imageWidth, imageHeight, sample)
    }

    fun sampleFor(scale: Double): Int {
        require(scale.isFinite())
        if (scale <= 0) return maxSample
        var sample = 1
        while (sample < maxSample && scale <= 1.0 / (sample * 2)) sample *= 2
        return sample
    }

    fun tilesFor(left: Double, top: Double, right: Double, bottom: Double, sample: Int): List<SourceTileBounds> {
        require(listOf(left, top, right, bottom).all { it.isFinite() } && sample > 0 && sample and (sample - 1) == 0)
        val x0 = maxOf(0.0, left); val y0 = maxOf(0.0, top)
        val x1 = minOf(imageWidth.toDouble(), right); val y1 = minOf(imageHeight.toDouble(), bottom)
        if (x0 >= x1 || y0 >= y1) return emptyList()
        val span = tileSize.toLong() * sample
        val firstCol = floor(x0 / span).toLong(); val lastCol = ceil(x1 / span).toLong() - 1
        val firstRow = floor(y0 / span).toLong(); val lastRow = ceil(y1 / span).toLong() - 1
        // shortcut: reject more than 4,096 viewport tiles; choose a coarser level for a larger viewport.
        require((lastCol - firstCol + 1) * (lastRow - firstRow + 1) <= 4096)
        return buildList {
            for (row in firstRow..lastRow) for (col in firstCol..lastCol) {
                val x = col * span; val y = row * span
                add(SourceTileBounds(x.toInt(), y.toInt(), minOf(x + span, imageWidth.toLong()).toInt(),
                    minOf(y + span, imageHeight.toLong()).toInt(), sample))
            }
        }
    }
}
