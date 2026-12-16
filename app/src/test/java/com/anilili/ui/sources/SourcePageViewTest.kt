package com.anilili.ui.sources

import android.app.Application
import android.app.Activity
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.anilili.data.reading.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.junit.rules.SetSystemPropertyRule
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourcePageViewTest {
    @get:Rule val systemProperties = SetSystemPropertyRule()
    @Test fun pageFocusIsReportedBeforeAToolbarControlTakesFocus() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        var reported = 0
        val view = SourcePageView(activity.get(), open = { _, _ -> throw CancellationException() }, verify = {},
            initialFraction = 0.0, position = {}, turn = { false }, failed = { fail("Cancelled focus fixture failed") }, focused = { reported++ })
        val button = android.widget.Button(activity.get()).apply { text = "Translate"; isFocusableInTouchMode = true }
        val parent = android.widget.LinearLayout(activity.get()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(view, ViewGroup.LayoutParams(200, 200)); addView(button, ViewGroup.LayoutParams(200, 80))
        }
        try {
            activity.get().setContentView(parent); activity.windowFocusChanged(true)
            assertTrue(view.requestFocus()); val before = reported; assertTrue(before > 0)
            assertTrue(button.requestFocus()); assertFalse(view.hasFocus()); assertEquals(before, reported)
            assertTrue(view.requestFocus()); assertEquals(before + 1, reported)
        } finally { view.dispose(); activity.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle() }
    }
    @Test fun cropRestartWaitsForTheRetiredPageBeforeOpeningAnotherDecoder() = runBlocking<Unit> {
        systemProperties.set("robolectric.areWindowsMarkedVisible", "true")
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val started = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val view = SourcePageView(activity.get(), open = { _, _ ->
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { closing.complete(Unit); release.await() } }
            } else throw CancellationException("Fixture complete")
        }, verify = {}, initialFraction = 0.0, position = {}, turn = { false }, failed = { fail("Cancellation became an image error") })
        try {
            activity.get().setContentView(view, ViewGroup.LayoutParams(300, 400))
            activity.windowFocusChanged(true)
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            view.layout(0, 0, 300, 400)
            assertTrue("Reader fixture must be attached", view.isAttachedToWindow)
            assertTrue("Reader fixture must be shown", view.isShown)
            assertEquals("Reader fixture window must be visible", View.VISIBLE, view.windowVisibility)
            withTimeout(5000) {
                while (!started.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS); delay(10) }
            }
            view.configure(ReaderPreferences(buildJsonObject { put("cropBorders", true) }), android.graphics.Color.BLACK)
            withTimeout(5000) {
                while (!closing.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS); delay(10) }
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, calls.get())
            release.complete(Unit)
            withTimeout(5000) {
                while (calls.get() < 2) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS); delay(10) }
            }
            assertEquals(2, calls.get())
        } finally { release.complete(Unit); view.dispose(); activity.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle() }
    }
    @Test fun horizontalEdgesOfferTheOtherSpreadSideBeforeTurningButPageKeysStillTurn() {
        val crossed = mutableListOf<Boolean>()
        val turns = mutableListOf<Int>()
        var neighbor = true
        val view = SourcePageView(RuntimeEnvironment.getApplication(), open = { _, _ -> error("No image requested") },
            verify = {}, initialFraction = 0.0, position = {}, turn = { turns.add(it); true }, failed = {},
            crossPage = { crossed.add(it); neighbor })
        fun key(code: Int) = view.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
        try {
            view.layout(0, 0, 300, 400)
            org.robolectric.util.ReflectionHelpers.setField(view, "viewport", SourceTileViewport(300, 400, 300, 400, 1.0))
            assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT))
            assertEquals(listOf(true), crossed); assertTrue(turns.isEmpty())
            neighbor = false
            assertTrue(key(KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals(listOf(true, false), crossed); assertEquals(listOf(-1), turns)
            assertTrue(key(KeyEvent.KEYCODE_PAGE_DOWN)); assertEquals(listOf(-1, 1), turns)
        } finally { view.dispose() }
    }

    @Test fun imageTapActionsIgnoreADragReturningToItsOriginCancellationAndDisabledInput() {
        val actions = mutableListOf<ReaderTapAction>()
        val turns = mutableListOf<Int>()
        val view = SourcePageView(RuntimeEnvironment.getApplication(), open = { _, _ -> error("No image requested") },
            verify = {}, initialFraction = 0.0, position = {}, turn = { turns.add(it); true }, failed = {}, action = actions::add)
        fun event(action: Int, x: Float, y: Float, time: Long) {
            val event = MotionEvent.obtain(0, time, action, x, y, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        try {
            view.layout(0, 0, 300, 400)
            org.robolectric.util.ReflectionHelpers.setField(view, "viewport", SourceTileViewport(300, 400, 300, 400, 1.0))
            event(MotionEvent.ACTION_DOWN, 270f, 200f, 0); event(MotionEvent.ACTION_UP, 270f, 200f, 100)
            assertEquals(listOf(1), turns); assertTrue(actions.isEmpty())
            event(MotionEvent.ACTION_DOWN, 150f, 200f, 200); event(MotionEvent.ACTION_UP, 150f, 200f, 300)
            assertEquals(listOf(ReaderTapAction.toggleMenu), actions)
            actions.clear(); turns.clear()
            event(MotionEvent.ACTION_DOWN, 150f, 200f, 400); event(MotionEvent.ACTION_MOVE, 190f, 200f, 450)
            event(MotionEvent.ACTION_UP, 150f, 200f, 500)
            event(MotionEvent.ACTION_DOWN, 150f, 200f, 600); event(MotionEvent.ACTION_CANCEL, 150f, 200f, 650)
            event(MotionEvent.ACTION_UP, 150f, 200f, 700)
            event(MotionEvent.ACTION_DOWN, 150f, 200f, 800); view.isEnabled = false
            event(MotionEvent.ACTION_UP, 150f, 200f, 900)
            assertTrue(actions.isEmpty()); assertTrue(turns.isEmpty())
            view.isEnabled = true
            assertTrue(view.isClickable)
            assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(listOf(ReaderTapAction.toggleMenu), actions)
        } finally { view.dispose() }
    }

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
