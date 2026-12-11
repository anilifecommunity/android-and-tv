package com.anilili.ui.sources

import android.app.Application
import android.app.Activity
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import com.anilili.data.reading.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourcePageViewTest {
    @Test fun readerMenuWorksBeforeAnImageLoadsAndDoesNotCaptureDisabledInput() {
        var opened = 0
        val view = SourcePageView(RuntimeEnvironment.getApplication(), open = { _, _ -> error("No image requested") },
            verify = {}, initialFraction = 0.0, position = {}, turn = { false }, failed = {}, menu = { opened++ })
        try {
            assertTrue(view.onKeyDown(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
            assertEquals(1, opened)
            view.isEnabled = false
            view.onKeyDown(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
            assertEquals(1, opened)
        } finally { view.dispose() }
    }

    @Test fun swappingHidingAndDisposingFramesReleaseEveryDisplayedLease() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val view = SourcePageView(RuntimeEnvironment.getApplication(), open = { _, _ -> error("Detached view opened a page") },
            verify = {}, initialFraction = 0.0, position = { fail("No page drawn") }, turn = { false }, failed = { fail("No page opened") })
        fun frame(bitmap: Bitmap) = SourceTileFrame(listOf(SourceTileBounds(0, 0, 4, 4, 1) to SourceBitmapLease.own(bitmap)))
        val first = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val third = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            // API22 does not dispatch visibility callbacks for a detached fixture.
            activity.get().setContentView(view, ViewGroup.LayoutParams(0, 0))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(view.isAttachedToWindow)
            view.replaceFrame(frame(first)); assertFalse(first.isRecycled)
            view.replaceFrame(frame(second)); assertTrue(first.isRecycled); assertFalse(second.isRecycled)
            view.visibility = View.INVISIBLE
            assertTrue(second.isRecycled)
            view.replaceFrame(frame(third))
            view.dispose(); view.dispose()
            assertTrue(third.isRecycled)
        } finally { view.dispose(); activity.pause().stop().destroy() }
    }
}
