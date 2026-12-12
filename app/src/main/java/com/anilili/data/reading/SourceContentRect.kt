package com.anilili.data.reading

import kotlin.math.abs

internal data class SourceContentRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** Pinned edge-colour/stride/tolerance crop, applied only to the bounded native preview. */
internal fun findSourceContentRect(width: Int, height: Int, pixel: (Int, Int) -> Int): SourceContentRect {
    require(width in 1..2048 && height in 1..2048)
    fun near(value: Int, reference: Int) = abs((value and 255) - (reference and 255)) <= 12 &&
        abs((value ushr 8 and 255) - (reference ushr 8 and 255)) <= 12 &&
        abs((value ushr 16 and 255) - (reference ushr 16 and 255)) <= 12
    val xStep = maxOf(1, width / 64); val yStep = maxOf(1, height / 64)
    fun row(y: Int, reference: Int): Boolean {
        for (x in 0 until width step xStep) if (!near(pixel(x, y), reference)) return false
        return near(pixel(width - 1, y), reference)
    }
    fun column(x: Int, reference: Int): Boolean {
        for (y in 0 until height step yStep) if (!near(pixel(x, y), reference)) return false
        return near(pixel(x, height - 1), reference)
    }
    val maxX = (width * 0.4).toInt(); val maxY = (height * 0.4).toInt()
    val topRef = pixel(0, 0); val bottomRef = pixel(0, height - 1); val rightRef = pixel(width - 1, 0)
    var top = 0; var bottom = height; var left = 0; var right = width
    while (top < maxY && row(top, topRef)) top++
    while (bottom > height - maxY && bottom > top + 1 && row(bottom - 1, bottomRef)) bottom--
    while (left < maxX && column(left, topRef)) left++
    while (right > width - maxX && right > left + 1 && column(right - 1, rightRef)) right--
    return SourceContentRect(left, top, right, bottom)
}

internal fun SourceContentRect.originalCoordinates(previewWidth: Int, previewHeight: Int, width: Int, height: Int): SourceContentRect {
    require(previewWidth > 0 && previewHeight > 0 && width > 0 && height > 0)
    // Keep a preview pixel around detected artwork to avoid shaving ink at sampled boundaries.
    return SourceContentRect((maxOf(0, left - 1).toLong() * width / previewWidth).toInt(),
        (maxOf(0, top - 1).toLong() * height / previewHeight).toInt(),
        ((minOf(previewWidth, right + 1).toLong() * width + previewWidth - 1) / previewWidth).toInt().coerceAtMost(width),
        ((minOf(previewHeight, bottom + 1).toLong() * height + previewHeight - 1) / previewHeight).toInt().coerceAtMost(height))
}
