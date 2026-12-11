package com.anilili.ui.sources

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.view.WindowManager
import com.anilili.data.reading.ReaderPreferences
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReaderComfortTest {
    @Test fun changingAndClosingComfortRestoresTheExactPreviousHostValues() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = host.get()
        val window = activity.window
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.attributes = window.attributes.apply { screenBrightness = .65f }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val preferences = ReaderPreferences(buildJsonObject { put("brightness", .25); put("orientation", "portrait") })
        val lease = ReaderComfortLease(activity, window, preferences, false)
        try {
            assertEquals(.25f, window.attributes.screenBrightness, 0f)
            assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
            lease.close(); lease.close()
            assertEquals(.65f, window.attributes.screenBrightness, 0f)
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        } finally { lease.close(); host.pause().stop().destroy() }
    }

    @Test fun televisionDoesNotChangeOrientationAndRestoresAnExistingAwakeFlag() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = host.get()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lease = ReaderComfortLease(activity, activity.window, ReaderPreferences(buildJsonObject {
            put("keepScreenOn", false); put("orientation", "portrait")
        }), true)
        try {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, activity.requestedOrientation)
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lease.close()
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        } finally { lease.close(); host.pause().stop().destroy() }
    }
}
