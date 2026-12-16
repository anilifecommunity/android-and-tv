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

/** Real source indices stay stable; RTL changes only the physical order inside a pair. */
internal fun readerPageSpreads(count: Int, rtl: Boolean, wide: Set<Int> = emptySet()): List<List<Int>> {
    require(count in 0..2000 && wide.all { it in 0 until count })
    return buildList {
        var page = 0
        while (page < count) {
            if (page in wide || page + 1 >= count || page + 1 in wide) add(listOf(page++))
            else { add(if (rtl) listOf(page + 1, page) else listOf(page, page + 1)); page += 2 }
        }
    }
}

internal fun readerSpreadTurn(spreads: List<List<Int>>, page: Int, step: Int): Int? {
    require(step == -1 || step == 1)
    val index = spreads.indexOfFirst { page in it }
    if (index < 0) return null
    return spreads.getOrNull(index + step)?.maxOrNull()
}

internal fun readerSpreadNeighbor(pages: List<Int>, page: Int, right: Boolean): Int? {
    val index = pages.indexOf(page)
    return if (index < 0) null else pages.getOrNull(index + if (right) 1 else -1)
}

/** A missing side must not complete the spread; report the highest real page only after both draw. */
internal fun readerSpreadPosition(pages: List<Int>, positions: Map<Int, Double>): Pair<Int, Double>? {
    if (pages.isEmpty() || pages.any { positions[it]?.let { value -> value.isFinite() && value in 0.0..1.0 } != true }) return null
    val highest = pages.maxOrNull() ?: return null
    return highest to positions.getValue(highest)
}
