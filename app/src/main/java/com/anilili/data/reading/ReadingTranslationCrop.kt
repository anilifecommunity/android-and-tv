package com.anilili.data.reading

import kotlin.math.ceil
import kotlin.math.floor

/** Round outward to include visible pixels, then constrain OCR to the authenticated source content. */
internal fun readingTranslationCrop(content: SourceContentRect, left: Double, top: Double, right: Double, bottom: Double): SourceContentRect? {
    if (!listOf(left, top, right, bottom).all(Double::isFinite) || left >= right || top >= bottom) return null
    val l = maxOf(content.left.toDouble(), left); val t = maxOf(content.top.toDouble(), top)
    val r = minOf(content.right.toDouble(), right); val b = minOf(content.bottom.toDouble(), bottom)
    if (l >= r || t >= b) return null
    return SourceContentRect(floor(l).toInt(), floor(t).toInt(), ceil(r).toInt(), ceil(b).toInt())
}
