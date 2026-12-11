package com.anilili.ui.sources

import android.view.KeyEvent
import android.view.Window
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.reading.ReaderPreferences
import com.anilili.ui.watch.findActivity

/** Window-level interception also reaches the reader dialog; restore the actual previous callback. */
internal class ReaderVolumeKeysLease(private val window: Window, invert: Boolean, step: (Int) -> Unit) : AutoCloseable {
    private val previous = requireNotNull(window.callback)
    private var closed = false
    private val callback = object : Window.Callback by previous {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            if (!closed && volume && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
                if (event.action == KeyEvent.ACTION_DOWN) step(if ((event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) == invert) 1 else -1)
                return true
            }
            return previous.dispatchKeyEvent(event)
        }
    }
    init { window.callback = callback }
    override fun close() {
        closed = true
        if (window.callback === callback) window.callback = previous
    }
}

@Composable
internal fun ReaderVolumeKeys(preferences: ReaderPreferences, onStep: (Int) -> Unit) {
    if (!preferences.flag("volumeKeys") || AppGraph.isTv) return
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: view.context.findActivity()?.window
    val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
    val currentStep by rememberUpdatedState(onStep)
    val invert = preferences.flag("invertVolumeKeys")
    DisposableEffect(window, lifecycle, invert) {
        var lease: ReaderVolumeKeysLease? = null
        fun stop() { lease?.close(); lease = null }
        fun start() {
            if (lease == null && window != null && window.callback != null) lease = ReaderVolumeKeysLease(window, invert) { currentStep(it) }
        }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_RESUME -> start()
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) start()
        onDispose { lifecycle?.removeObserver(observer); stop() }
    }
}
