package com.anilili.data.reading

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class ReadingTranslationBubble(val region: Int, val bounds: RectF, val sourceBounds: RectF, val text: StaticLayout)

/** Source-space paragraphs shared by strip bands; callers build them off the UI thread. */
internal class ReadingTranslationOverlay private constructor(val width: Int, val height: Int,
    val bubbles: List<ReadingTranslationBubble>, private val background: Paint) {
    fun draw(canvas: Canvas, viewport: SourceTileViewport) {
        if (width != viewport.imageWidth || height != viewport.imageHeight) return
        val unit = width / PLANE
        val scale = (viewport.scale * unit).toFloat()
        if (!scale.isFinite() || scale <= 0) return
        for (bubble in bubbles) {
            val bounds = bubble.bounds
            val visible = readingOverlayBounds(bubble.sourceBounds, viewport) ?: continue
            val x = (viewport.screenLeft + (bounds.left * unit - viewport.left) * viewport.scale).toFloat()
            val y = (viewport.screenTop + (bounds.top * unit - viewport.top) * viewport.scale).toFloat()
            val saved = canvas.save()
            try {
                canvas.clipRect(visible)
                canvas.translate(x, y); canvas.scale(scale, scale)
                canvas.clipRect(0f, 0f, bounds.width(), bounds.height())
                canvas.drawRoundRect(0f, 0f, bounds.width(), bounds.height(), 3f, 3f, background)
                val fit = min(1f, min((bounds.width() - 2).coerceAtLeast(0f) / bubble.text.width,
                    (bounds.height() - 2).coerceAtLeast(0f) / bubble.text.height.coerceAtLeast(1)))
                canvas.translate((bounds.width() - bubble.text.width * fit) / 2, (bounds.height() - bubble.text.height * fit) / 2)
                canvas.scale(fit, fit); bubble.text.draw(canvas)
            } finally { canvas.restoreToCount(saved) }
        }
    }

    companion object {
        // A fixed measurement plane bounds paragraph widths even for 100,000-pixel sources.
        const val PLANE = 2048.0
        @Suppress("DEPRECATION")
        suspend fun build(result: ReadingPageTranslationResult, fontSize: Float,
            textColor: Int = android.graphics.Color.WHITE, backgroundColor: Int = android.graphics.Color.BLACK): ReadingTranslationOverlay {
            require(fontSize.isFinite() && fontSize in 1f..4096f)
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = textColor; textSize = fontSize; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            val page = RectF(0f, 0f, PLANE.toFloat(), (result.height * PLANE / result.width).toFloat())
            val regions = result.regions.withIndex().filter { it.value.translated.isNotBlank() &&
                it.value.bounds.left < it.value.bounds.right && it.value.bounds.top < it.value.bounds.bottom }
            val anchors = regions.map { (_, region) -> region.bounds.let {
                RectF((it.left * page.width()).toFloat(), (it.top * page.height()).toFloat(),
                    (it.right * page.width()).toFloat(), (it.bottom * page.height()).toFloat())
            } }
            val bubbles = mutableListOf<ReadingTranslationBubble>()
            val unit = result.width / PLANE
            fun bubble(index: Int, bounds: RectF, paragraph: StaticLayout) = ReadingTranslationBubble(index, bounds,
                RectF((bounds.left * unit).toFloat(), (bounds.top * unit).toFloat(), (bounds.right * unit).toFloat(), (bounds.bottom * unit).toFloat()), paragraph)
            for ((index, entry) in regions.withIndex()) {
                currentCoroutineContext().ensureActive()
                val anchor = anchors[index]
                val text = entry.value.translated
                val preferred = min(max(1f, Layout.getDesiredWidth(text, paint)), page.width() * .42f)
                val minimum = min(preferred, max(1f, anchor.width() - 2))
                val widths = listOf(preferred, max(minimum, preferred * .8f), max(minimum, preferred * .6f), minimum).distinct().sortedDescending()
                fun paragraph(width: Float) = StaticLayout(text, paint, ceil(width.toDouble()).toInt().coerceAtLeast(1), Layout.Alignment.ALIGN_CENTER, 1f, 0f, false)
                var selected: ReadingTranslationBubble? = null
                for (width in widths) {
                    currentCoroutineContext().ensureActive()
                    val layout = paragraph(width)
                    val w = min(page.width(), max(anchor.width(), width + 2))
                    val h = min(page.height(), max(anchor.height(), layout.height + 2f))
                    val candidates = readingBubbleCandidates(anchor, w, h, page)
                    val clear = candidates.firstOrNull { candidate ->
                        anchors.withIndex().none { (other, rect) -> other != index && RectF.intersects(candidate, RectF(rect).apply { inset(-1f, -1f) }) } &&
                            bubbles.none { RectF.intersects(candidate, RectF(it.bounds).apply { inset(-1f, -1f) }) }
                    }
                    if (clear != null) { selected = bubble(entry.index, clear, layout); break }
                }
                bubbles += selected ?: bubble(entry.index, RectF(anchor), paragraph(min(preferred, max(1f, anchor.width() - 2))))
            }
            return ReadingTranslationOverlay(result.width, result.height, java.util.Collections.unmodifiableList(bubbles), Paint().apply { color = backgroundColor })
        }
    }
}

/** Use the renderer's actual crop/pan/letterbox transform, never an independently fitted image. */
internal fun readingOverlayBounds(source: RectF, viewport: SourceTileViewport): RectF? {
    if (!source.left.isFinite() || !source.top.isFinite() || !source.right.isFinite() || !source.bottom.isFinite() || source.isEmpty) return null
    val left = max(source.left.toDouble(), viewport.left); val top = max(source.top.toDouble(), viewport.top)
    val right = min(source.right.toDouble(), viewport.right); val bottom = min(source.bottom.toDouble(), viewport.bottom)
    if (left >= right || top >= bottom) return null
    val mapped = RectF((viewport.screenLeft + (left - viewport.left) * viewport.scale).toFloat(),
        (viewport.screenTop + (top - viewport.top) * viewport.scale).toFloat(),
        (viewport.screenLeft + (right - viewport.left) * viewport.scale).toFloat(),
        (viewport.screenTop + (bottom - viewport.top) * viewport.scale).toFloat())
    if (!mapped.left.isFinite() || !mapped.top.isFinite() || !mapped.right.isFinite() || !mapped.bottom.isFinite()) return null
    return mapped.takeIf { it.intersect(0f, 0f, viewport.width.toFloat(), viewport.height.toFloat()) }
}

internal fun readingBubbleCandidates(anchor: RectF, width: Float, height: Float, page: RectF): List<RectF> {
    require(width > 0 && height > 0 && width <= page.width() && height <= page.height())
    return listOf(anchor.centerX() - width / 2, anchor.left, anchor.right - width).distinct().flatMap { x ->
        listOf(anchor.centerY() - height / 2, anchor.top, anchor.bottom - height).distinct().map { y ->
            val left = x.coerceIn(page.left, page.right - width); val top = y.coerceIn(page.top, page.bottom - height)
            RectF(left, top, left + width, top + height)
        }
    }.distinct().sortedBy { rect ->
        val dx = rect.centerX() - anchor.centerX(); val dy = rect.centerY() - anchor.centerY(); dx * dx + dy * dy
    }
}
