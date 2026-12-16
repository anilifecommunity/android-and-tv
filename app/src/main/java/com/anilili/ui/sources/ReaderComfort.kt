package com.anilili.ui.sources

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.reading.ReaderPreferences
import com.anilili.ui.watch.findActivity
import com.anilili.ui.dialogs.MidnightInlineNotice

/** Restore the actual prior host state, including when a reader is hidden before recomposition. */
internal class ReaderComfortLease(private val activity: Activity?, private val window: Window,
    preferences: ReaderPreferences, private val isTv: Boolean) : AutoCloseable {
    private val brightness = window.attributes.screenBrightness
    private val keepOn = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    private val orientation = activity?.requestedOrientation
    @Suppress("DEPRECATION") private val legacyBars = window.decorView.systemUiVisibility
    private val insets = WindowInsetsControllerCompat(window, window.decorView)
    private val behavior = insets.systemBarsBehavior
    private val visible = ViewCompat.getRootWindowInsets(window.decorView)
    private val status = visible?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
    private val navigation = visible?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
    private var closed = false
    private var orientationChanged = false
    var orientationAvailable = true
        private set

    init {
        window.setFlags(if (preferences.flag("keepScreenOn")) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0,
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = preferences.number("brightness").toFloat() }
        if (!isTv && activity != null) {
            try {
                activity.requestedOrientation = when (preferences.text("orientation")) {
                    "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else -> orientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                orientationChanged = true
            } catch (_: IllegalStateException) { orientationAvailable = false }
        }
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (preferences.flag("fullscreen")) insets.hide(WindowInsetsCompat.Type.systemBars()) else insets.show(WindowInsetsCompat.Type.systemBars())
    }
    @Suppress("DEPRECATION")
    override fun close() {
        if (closed) return
        closed = true
        window.attributes = window.attributes.apply { screenBrightness = brightness }
        window.setFlags(keepOn, WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (orientationChanged && activity != null && orientation != null) activity.requestedOrientation = orientation
        insets.systemBarsBehavior = behavior
        if (status) insets.show(WindowInsetsCompat.Type.statusBars()) else insets.hide(WindowInsetsCompat.Type.statusBars())
        if (navigation) insets.show(WindowInsetsCompat.Type.navigationBars()) else insets.hide(WindowInsetsCompat.Type.navigationBars())
        if (Build.VERSION.SDK_INT < 30) window.decorView.systemUiVisibility = legacyBars
    }
}

@Composable
internal fun ReaderComfort(preferences: ReaderPreferences) {
    val view = LocalView.current
    val activity = view.context.findActivity()
    val window = (view.parent as? DialogWindowProvider)?.window ?: activity?.window
    val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
    var unavailable by remember(window, preferences) { mutableStateOf(false) }
    DisposableEffect(window, activity, lifecycle, preferences) {
        var lease: ReaderComfortLease? = null
        fun stop() { lease?.close(); lease = null }
        fun start() {
            if (lease == null && window != null) {
                lease = ReaderComfortLease(activity, window, preferences, AppGraph.isTv)
                unavailable = lease?.orientationAvailable == false
            }
        }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) start()
        onDispose { lifecycle?.removeObserver(observer); stop() }
    }
    if (unavailable) MidnightInlineNotice("The device cannot change orientation in this reader.")
}
