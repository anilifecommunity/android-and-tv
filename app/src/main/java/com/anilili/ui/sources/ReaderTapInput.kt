package com.anilili.ui.sources

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import com.anilili.data.reading.*

@Composable
internal fun Modifier.readerTapInput(preferences: ReaderPreferences, scroll: Boolean, rtl: Boolean, enabled: Boolean,
    onAction: (ReaderTapAction) -> Unit): Modifier {
    val currentAction by rememberUpdatedState(onAction)
    val raw = preferences.text(if (scroll) "tapZonesScroll" else "tapZonesPaged")
    return pointerInput(raw, scroll, rtl, enabled) {
        if (!enabled) return@pointerInput
        val layout = ReaderTapLayout.decode(raw, scroll)
        val tap = ReaderTapGesture(viewConfiguration.touchSlop.toDouble())
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            tap.begin(down.position.x.toDouble(), down.position.y.toDouble(), down.uptimeMillis)
            var last = down
            var consumed = down.isConsumed
            do {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val tracked = event.changes.firstOrNull { it.id == down.id }
                if (tracked == null) tap.cancel() else {
                    last = tracked
                    tap.move(last.position.x.toDouble(), last.position.y.toDouble(), event.changes.size)
                }
                consumed = consumed || event.changes.any { it.isConsumed }
            } while (event.changes.any { it.pressed })
            if (tap.end(last.position.x.toDouble(), last.position.y.toDouble(), last.uptimeMillis) && !consumed && size.width > 0 && size.height > 0) {
                val action = layout.actionAt(last.position.x.toDouble() / size.width, last.position.y.toDouble() / size.height, rtl)
                if (action != ReaderTapAction.none) currentAction(action)
            }
        }
    }
}
