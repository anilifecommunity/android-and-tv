package com.anilili.data.reading

internal fun readerImageMode(settings: ReaderPreferenceState, firstWidth: Int = 0, firstHeight: Int = 0): String {
    val mode = settings.effective.text("readingMode")
    return if (settings.modeOverride == null && settings.effective.flag("autoWebtoon") && mode in setOf("ltr", "rtl") &&
        firstWidth > 0 && firstHeight.toDouble() / firstWidth >= 2.5) "webtoon" else mode
}

/** Logical source page order is unchanged; only the gesture that advances it follows direction. */
internal fun readerHorizontalPageStep(mode: String, forward: Boolean): Int =
    (if (forward) 1 else -1) * (if (mode == "rtl") -1 else 1)

internal fun readerSwipeStep(mode: String, start: SourceTileViewport, dx: Double, dy: Double, threshold: Double): Int? {
    require(dx.isFinite() && dy.isFinite() && threshold.isFinite() && threshold > 0)
    return if (mode == "vertical_paged") {
        when {
            kotlin.math.abs(dy) < threshold || kotlin.math.abs(dy) < kotlin.math.abs(dx) * 1.5 -> null
            dy < 0 && start.top >= start.maxTop - 0.5 -> 1
            dy > 0 && start.top <= start.content.top + 0.5 -> -1
            else -> null
        }
    } else {
        when {
            kotlin.math.abs(dx) < threshold || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.5 -> null
            dx < 0 && start.left >= start.maxLeft - 0.5 -> readerHorizontalPageStep(mode, true)
            dx > 0 && start.left <= start.content.left + 0.5 -> readerHorizontalPageStep(mode, false)
            else -> null
        }
    }
}
