package com.anilili.data.reading

import com.anilili.data.extensions.requireSourceImageDimensions
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class SourceStripShape(val width: Int, val height: Int,
    val content: SourceContentRect = SourceContentRect(0, 0, width, height)) {
    init {
        requireSourceImageDimensions(width, height)
        require(content.left >= 0 && content.top >= 0 && content.right <= width && content.bottom <= height && content.width > 0 && content.height > 0)
    }
}

internal data class SourceStripBand(val page: Int, val key: String, val content: SourceContentRect?, val height: Int, val last: Boolean)
internal data class SourceStripAnchor(val page: Int, val sourceY: Double, val screenY: Double)

/** A source-row prefix index avoids giant layout items and a widget or bitmap per offscreen band. */
internal class SourceStripLayout(private val pageIds: List<String>, private val shapes: Map<Int, SourceStripShape>,
    val width: Int, val height: Int, val zoom: Double = 1.0) {
    private val starts = IntArray(pageIds.size + 1)
    private val rows = IntArray(pageIds.size)
    val size get() = starts.last()
    init {
        require(pageIds.size in 1..2000 && pageIds.distinct().size == pageIds.size && pageIds.all(IMAGE_PAGE_ID::matches))
        require(width in 1..60_000 && height in 1..60_000 && zoom.isFinite() && zoom in 1.0..4.0 && shapes.keys.all { it in pageIds.indices })
        for (page in pageIds.indices) {
            val shape = shapes[page]
            val count = if (shape == null) 1 else {
                val scale = width.toDouble() * zoom / shape.content.width
                rows[page] = maxOf(1, (height / scale).toInt())
                check(ceil(minOf(rows[page], shape.content.height) * scale) in 1.0..60_000.0) { "This strip needs paged mode" }
                ceil(shape.content.height.toDouble() / rows[page]).toInt()
            }
            // shortcut: index at most 131072 tile bands; use paged mode for exceptional larger strips.
            check(count <= 131_072 - starts[page]) { "This strip needs paged mode" }
            starts[page + 1] = starts[page] + count
        }
    }

    fun band(index: Int): SourceStripBand {
        require(index in 0 until size)
        val found = starts.binarySearch(index)
        val page = if (found >= 0) found else -found - 2
        val shape = shapes[page] ?: return SourceStripBand(page, "${pageIds[page]}:pending", null, height, true)
        val ordinal = index - starts[page]
        val top = shape.content.top + ordinal.toLong() * rows[page]
        val bottom = minOf(shape.content.bottom.toLong(), top + rows[page])
        val pixels = ceil((bottom - top) * width.toDouble() * zoom / shape.content.width)
        check(pixels in 1.0..60_000.0) { "This strip needs paged mode" }
        return SourceStripBand(page, "${pageIds[page]}:$top", SourceContentRect(shape.content.left, top.toInt(), shape.content.right, bottom.toInt()),
            pixels.toInt(), index + 1 == starts[page + 1])
    }

    fun itemFor(page: Int, fraction: Double): Pair<Int, Int> {
        require(page in pageIds.indices && fraction.isFinite() && fraction in 0.0..1.0)
        val shape = shapes[page] ?: return starts[page] to 0
        val scale = width.toDouble() * zoom / shape.content.width
        val maximum = maxOf(0.0, shape.content.height - height / scale)
        val source = maximum * fraction
        val ordinal = (source / rows[page]).toInt().coerceAtMost(starts[page + 1] - starts[page] - 1)
        return starts[page] + ordinal to ((source - ordinal.toLong() * rows[page]) * scale).toInt().coerceAtLeast(0)
    }

    fun fractionAt(index: Int, scrollOffset: Int): Double {
        require(scrollOffset >= 0)
        val band = band(index)
        val shape = shapes[band.page] ?: return 0.0
        val bounds = requireNotNull(band.content)
        val scale = width.toDouble() * zoom / shape.content.width
        val maximum = maxOf(0.0, shape.content.height - height / scale)
        if (maximum == 0.0) return 1.0
        return ((bounds.top - shape.content.top + scrollOffset / scale) / maximum).coerceIn(0.0, 1.0)
    }

    fun sourceAnchor(index: Int, within: Double, screenY: Double): SourceStripAnchor? {
        require(within.isFinite() && screenY.isFinite())
        val band = band(index)
        val shape = shapes[band.page] ?: return null
        val content = requireNotNull(band.content)
        val scale = width.toDouble() * zoom / shape.content.width
        return SourceStripAnchor(band.page, (content.top + within / scale).coerceIn(content.top.toDouble(), content.bottom.toDouble()), screenY)
    }

    fun itemAtSource(anchor: SourceStripAnchor): Pair<Int, Int> {
        require(anchor.page in pageIds.indices && anchor.sourceY.isFinite() && anchor.screenY.isFinite())
        val shape = requireNotNull(shapes[anchor.page])
        val source = anchor.sourceY.coerceIn(shape.content.top.toDouble(), shape.content.bottom.toDouble()) - shape.content.top
        val ordinal = (source / rows[anchor.page]).toInt().coerceAtMost(starts[anchor.page + 1] - starts[anchor.page] - 1)
        val scale = width.toDouble() * zoom / shape.content.width
        return starts[anchor.page] + ordinal to ((source - ordinal.toLong() * rows[anchor.page]) * scale - anchor.screenY).roundToInt()
    }

    fun mostVisiblePage(visiblePixels: Map<Int, Int>): Int? {
        val fractions = mutableMapOf<Int, Double>()
        for ((index, pixels) in visiblePixels) {
            require(pixels >= 0)
            val band = band(index)
            val shape = shapes[band.page] ?: continue
            val total = shape.content.height * width.toDouble() * zoom / shape.content.width
            fractions[band.page] = minOf(1.0, (fractions[band.page] ?: 0.0) + minOf(pixels, band.height) / total)
        }
        return fractions.entries.filter { it.value > 0 }.maxWithOrNull(compareBy<Map.Entry<Int, Double>> { it.value }.thenBy { -it.key })?.key
    }

    /** Visible rows span at most one window plus a partial band at either end. */
    fun bitmapBudget(allowance: Int, bandHeight: Int): Int {
        require(allowance in 4..MAX_SOURCE_TILE_PAGE_BYTES && bandHeight > 0)
        val maximumBand = maxOf(height.toDouble(), width * zoom)
        return (allowance.toDouble() * bandHeight / (2 * (height + 2 * maximumBand))).toInt().coerceIn(4, allowance)
    }
}
