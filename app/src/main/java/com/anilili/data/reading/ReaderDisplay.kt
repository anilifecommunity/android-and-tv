package com.anilili.data.reading

/** Pinned fit and standard colour-filter rules, applied to the bounded native viewport. */
internal fun readerFitScale(mode: String, imageWidth: Int, imageHeight: Int, width: Int, height: Int): Double {
    require(imageWidth > 0 && imageHeight > 0 && width > 0 && height > 0)
    val x = width.toDouble() / imageWidth; val y = height.toDouble() / imageHeight
    return when (mode) {
        "width" -> x
        "height" -> y
        "original" -> 1.0
        "smart" -> if (imageWidth.toDouble() / imageHeight < width.toDouble() / height) x else y
        else -> minOf(x, y)
    }
}

internal fun readerColorMatrix(key: String): FloatArray? = when (key) {
    "grayscale" -> floatArrayOf(
        .2126f, .7152f, .0722f, 0f, 0f, .2126f, .7152f, .0722f, 0f, 0f,
        .2126f, .7152f, .0722f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
    "invert" -> floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f,
        0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)
    "sepia" -> floatArrayOf(.393f, .769f, .189f, 0f, 0f, .349f, .686f, .168f, 0f, 0f,
        .272f, .534f, .131f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
    else -> null
}
