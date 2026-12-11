package com.anilili.ui.sources

import android.app.Application
import android.graphics.Bitmap
import android.view.View
import com.anilili.data.reading.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourcePageViewTest {
    @Test fun swappingHidingAndDisposingFramesReleaseEveryDisplayedLease() {
        val view = SourcePageView(RuntimeEnvironment.getApplication(), open = { _, _ -> error("Detached view opened a page") },
            verify = {}, initialFraction = 0.0, position = { fail("No page drawn") }, turn = {}, failed = { fail("No page opened") })
        fun frame(bitmap: Bitmap) = SourceTileFrame(listOf(SourceTileBounds(0, 0, 4, 4, 1) to SourceBitmapLease.own(bitmap)))
        val first = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            view.replaceFrame(frame(first)); assertFalse(first.isRecycled)
            view.replaceFrame(frame(second)); assertTrue(first.isRecycled); assertFalse(second.isRecycled)
            view.visibility = View.INVISIBLE
            assertTrue(second.isRecycled)
            view.dispose(); view.dispose()
        } finally { view.dispose() }
    }
}
