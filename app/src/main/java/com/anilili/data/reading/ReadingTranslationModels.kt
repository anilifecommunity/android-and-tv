package com.anilili.data.reading

import com.anilili.data.extensions.requireSourceImageDimensions

internal enum class ReadingTranslationEngine { ONLINE, OFFLINE }
internal enum class ReadingOcrScript { LATIN, CHINESE, DEVANAGARI, JAPANESE, KOREAN }

internal data class ReadingTextBounds(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init { require(listOf(left, top, right, bottom).all(Double::isFinite) && left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left <= right && top <= bottom) }
}

internal data class ReadingOcrRegion(val text: String, val bounds: ReadingTextBounds) {
    init { require(text.length in 1..16_384 && Charsets.UTF_8.newEncoder().canEncode(text)) }
}

internal class ReadingPageOcrResult(val width: Int, val height: Int, regions: List<ReadingOcrRegion>) {
    val regions = regions.toList()
    init { requireSourceImageDimensions(width, height); require(regions.size <= 512 && regions.sumOf { it.text.length.toLong() } <= 100_000) }
}

internal data class ReadingTranslationModelStatus(val ocrReady: Boolean, val sourceReady: Boolean, val targetReady: Boolean) {
    fun ready(engine: ReadingTranslationEngine) = ocrReady && (engine == ReadingTranslationEngine.ONLINE || sourceReady && targetReady)
    fun requiresConsent(engine: ReadingTranslationEngine) = !ready(engine)
}

internal class ReadingTranslationException(val code: String, cause: Throwable? = null) :
    Exception("Reading translation could not complete ($code)", cause)

/** Map recognized coordinates back through a bounded source crop, without an EXIF rotation twice. */
internal fun readingOcrBounds(left: Int, top: Int, right: Int, bottom: Int, bitmapWidth: Int, bitmapHeight: Int,
    crop: SourceContentRect, pageWidth: Int, pageHeight: Int): ReadingTextBounds {
    require(bitmapWidth > 0 && bitmapHeight > 0 && left <= right && top <= bottom)
    requireSourceImageDimensions(pageWidth, pageHeight)
    require(crop.left >= 0 && crop.top >= 0 && crop.right <= pageWidth && crop.bottom <= pageHeight && crop.width > 0 && crop.height > 0)
    val x = left.toDouble().coerceIn(0.0, bitmapWidth.toDouble()) / bitmapWidth
    val y = top.toDouble().coerceIn(0.0, bitmapHeight.toDouble()) / bitmapHeight
    val r = right.toDouble().coerceIn(0.0, bitmapWidth.toDouble()) / bitmapWidth
    val b = bottom.toDouble().coerceIn(0.0, bitmapHeight.toDouble()) / bitmapHeight
    return ReadingTextBounds((crop.left + x * crop.width) / pageWidth, (crop.top + y * crop.height) / pageHeight,
        (crop.left + r * crop.width) / pageWidth, (crop.top + b * crop.height) / pageHeight)
}
