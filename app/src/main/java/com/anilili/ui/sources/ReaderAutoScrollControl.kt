package com.anilili.ui.sources

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.*
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.MidnightQuietAction

@Composable
internal fun ReaderAutoScrollControl(preferences: ReaderPreferences, running: MutableState<Boolean>, paused: Boolean,
    paged: Boolean, showButton: Boolean = true, onStep: suspend (ReaderAutoScrollStep) -> Boolean) {
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val visible = preferences.flag("autoScrollButton")
    val currentPaused by rememberUpdatedState(paused)
    val speed by rememberUpdatedState(preferences.number("autoScrollSpeed"))
    val currentStep by rememberUpdatedState(onStep)
    LaunchedEffect(visible) { if (!visible) running.value = false }
    LaunchedEffect(running.value, lifecycle, paged, visible) {
        if (!running.value || !visible) return@LaunchedEffect
        lifecycle?.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val clock = ReaderAutoScrollClock()
            while (true) {
                withFrameNanos { }
                val step = clock.tick(SystemClock.uptimeMillis(), speed, paged, currentPaused)
                if ((step.advancePage || step.pixels > 0) && !currentStep(step)) { running.value = false; break }
            }
        }
    }
    if (visible && showButton) MidnightQuietAction(if (running.value) "Stop auto-scroll" else "Start auto-scroll",
        { running.value = !running.value }, enabled = lifecycle != null)
}
