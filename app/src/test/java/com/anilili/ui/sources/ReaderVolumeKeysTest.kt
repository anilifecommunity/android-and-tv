package com.anilili.ui.sources

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.view.KeyEvent
import android.view.Window
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReaderVolumeKeysTest {
    @Test fun activityAndDialogWindowsHandlePressReleaseRepeatAndInversion() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            for (window in listOf(activity.get().window, requireNotNull(Dialog(activity.get()).window))) {
                val original = window.callback
                val delegated = mutableListOf<Int>()
                val previous = object : Window.Callback by original {
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean { delegated += event.keyCode; return false }
                }
                window.callback = previous
                for (invert in listOf(false, true)) {
                    val steps = mutableListOf<Int>()
                    val lease = ReaderVolumeKeysLease(window, invert, steps::add)
                    val intercepted = window.callback
                    try {
                        for (code in listOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP)) {
                            assertTrue(intercepted.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0)))
                            assertTrue(intercepted.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 1)))
                            assertTrue(intercepted.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                        }
                        assertEquals(if (invert) listOf(-1, -1, 1, 1) else listOf(1, 1, -1, -1), steps)
                        assertFalse(intercepted.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)))
                        assertFalse(intercepted.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
                    } finally { lease.close(); lease.close() }
                    assertSame(previous, window.callback)
                    assertFalse(intercepted.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)))
                    assertEquals(4, steps.size)
                }
                assertEquals(6, delegated.size)
                window.callback = original
            }
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun closingDoesNotOverwriteANewerWindowCallbackAndTheOldLeaseStopsCapturing() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val window = activity.get().window
            val original = window.callback
            val previous = object : Window.Callback by original {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean = false
            }
            window.callback = previous
            val lease = ReaderVolumeKeysLease(window, false) { fail("Closed callback consumed volume") }
            val newer = object : Window.Callback by window.callback {}
            window.callback = newer
            lease.close()
            assertSame(newer, window.callback)
            assertFalse(newer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)))
            window.callback = original
        } finally { activity.pause().stop().destroy() }
    }
}
