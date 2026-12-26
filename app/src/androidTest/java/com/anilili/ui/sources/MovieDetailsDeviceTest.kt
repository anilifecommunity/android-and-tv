package com.anilili.ui.sources

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anilili.MainActivity
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.rememberAppDeviceProfile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Runs on both APKs. No provider package or network request is needed for the title fixture. */
@RunWith(AndroidJUnit4::class)
class MovieDetailsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    // API 22 does not search the virtual Compose descendants via findAccessibilityNodeInfosByText.
    private fun matchingNode(node: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && node.text?.contains(text, ignoreCase = true) == true) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            matchingNode(child, text)?.let { return it }
        }
        return null
    }

    private fun find(text: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) matchingNode(root, text)?.let { return it }
            SystemClock.sleep(150)
        }
        throw AssertionError("Missing action $text")
    }

    private fun checkAction(kind: MediaKind, button: String) {
        val binding = MediaSourceRef("js", "repository", "fixture", "test", IdentityProvenance("fixture"))
        val media = MediaRef(kind, binding.mediaKey(kind), emptyList(), sourceRef = binding)
        val source = InstalledExtensionSource("a".repeat(64), "https://fixture.invalid", "js:fixture", "Fixture",
            "1", 1, "b".repeat(64), 1, true, null)
        val title = SourceMediaItem("default", null, media, "local", "Sample title", null, null, null,
            listOf("Drama"), null, false, null, "1080p", null, null, null, emptyList())
        fun unit(id: String, season: Long?) = SourceMediaUnit("default", null, media, id, "local", "Sample $id",
            if (season == null) null else "1", season, null, null, null, null, null, null)
        val first = unit("first", if (kind == MediaKind.TV) 1 else null)
        val units = if (kind == MediaKind.TV) listOf(unit("second", 2), first) else listOf(first)
        val detail = SourceMediaDetail(title, "Sample description", null, null, units)
        val chosen = AtomicReference<SourceMediaUnit>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalAppDeviceProfile provides rememberAppDeviceProfile()) {
                        MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                            MovieDetails(detail, source, SourceBrowseState(detail = detail, units = units),
                                null, rememberLazyListState(), Modifier.fillMaxSize(), {},
                                { selected, _ -> chosen.set(selected) }, emptyList(), {})
                        }
                    }
                }
            }
            find("1080p")
            var action = find(button)
            while (!action.isClickable) action = requireNotNull(action.parent)
            assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            assertSame(first, chosen.get())
        }
    }

    @Test fun movieUsesWatchMovieAction() = checkAction(MediaKind.MOVIE, "Watch movie")
    @Test fun seriesStartsWithFirstNumberedSeason() = checkAction(MediaKind.TV, "Play episode")
}
