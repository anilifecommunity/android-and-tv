package com.anilili.ui.nav

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import java.io.File
import com.anilili.AnililiLinkActivity
import com.anilili.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LocalVideoLinkTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val uri = "content://media/external/video/42?name=My%20video.mkv&token=local"

    @Test
    fun `content video is explicit and never consumes auth or web links`() {
        assertEquals(uri, localVideoUri(app, uri, "video/mp4"))
        assertNull(localVideoUri(app, uri, null))
        assertNull(localVideoUri(app, Intent(Intent.ACTION_SEND, Uri.parse(uri)).setType("video/mp4")))
        for (text in listOf("anilife://auth/simkl?code=abc", "anilife://anime/1", "https://example.com/a.mp4", "http://example.com/a.mp4", "data:video/mp4,x", "content:video", "content:///a.mp4", "content://media", "content://person@media/a.mp4", "content://media/a.mp4#fragment")) {
            assertNull(text, localVideoUri(app, text, "video/mp4"))
        }
    }

    @Test
    fun `nonvideo private and adaptive input is refused before player routing`() {
        for (text in listOf("content://${app.packageName}.files/report.mp4", "content://${app.packageName}/private.mp4", "content://media/a.m3u8", "content://media/a%2Empd", "file:///data/data/${app.packageName}/files/a.mp4", "file:///storage/emulated/0/Android/data/${app.packageName}/files/a.mp4", "file:///storage/emulated/0/Movies/a.pdf", "file://server/storage/a.mp4", "file:///storage/emulated/0/../../../data/private.mp4")) {
            assertNull(text, localVideoUri(app, text, "video/mp4"))
        }
        assertNull(localVideoUri(app, "content://media/" + "a".repeat(16_384), "video/mp4"))
        assertNull(localVideoUri(app, "content://media/a\n.mp4", "video/mp4"))
        assertNull(localVideoUri(app, "content://media/a.pdf", "application/pdf"))
        assertEquals("content://media/a.MKV", localVideoUri(app, "content://media/a.MKV", "application/octet-stream"))
    }

    @Test
    fun `public file videos use canonical Android storage paths`() {
        // Windows does not have Android's canonical /storage filesystem; Linux CI covers these paths.
        assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        assertEquals("file:///storage/emulated/0/Movies/A.MKV", localVideoUri(app, "file:///storage/emulated/0/Movies/A.MKV", null))
        assertEquals("file:///storage/ABCD/Movies/a.mp4", localVideoUri(app, "file:///storage/ABCD/Movies/a.mp4", "video/mp4"))
    }

    @Test
    fun `the platform shared storage root works without an assumed OEM mount path`() {
        val shared = File(Environment.getExternalStorageDirectory(), "Movies/A.MKV").toURI().toASCIIString()
        assertEquals(shared, localVideoUri(app, shared, "video/mp4"))
        val private = File(Environment.getExternalStorageDirectory(), "Android/data/${app.packageName}/a.mp4")
            .toURI().toASCIIString()
        assertNull(localVideoUri(app, private, "video/mp4"))
    }

    @Test
    fun `cold trampoline forwards just the selected read grant into the app task`() {
        val source = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "video/mp4").apply {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            clipData = ClipData.newRawUri("Video", Uri.parse(uri)).apply {
                addItem(ClipData.Item(Uri.parse("content://media/unrelated")))
            }
        }
        val activity = Robolectric.buildActivity(AnililiLinkActivity::class.java, source).create().get()
        val forwarded = shadowOf(activity).nextStartedActivity
        assertTrue(activity.isFinishing)
        assertEquals(MainActivity::class.java.name, forwarded.component?.className)
        assertEquals(uri, forwarded.dataString)
        assertEquals("video/mp4", forwarded.type)
        assertEquals(1, forwarded.clipData?.itemCount)
        assertEquals(uri, forwarded.clipData?.getItemAt(0)?.uri.toString())
        assertTrue(forwarded.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(forwarded.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(0, forwarded.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
    }

    @Test
    fun `local route round trip keeps the entire URI without exposing it in diagnostics`() {
        val route = Routes.localVideo(uri)
        assertEquals(uri, Uri.decode(route.removePrefix("local-video/")))
        assertFalse(route in Routes.tabRoutes)
        assertEquals("local-video", routeForDiagnostics(route))
        assertEquals("local media", intentDataForDiagnostics(Intent(Intent.ACTION_VIEW, Uri.parse(uri))))
        assertEquals("My video.mkv", localVideoTitle("content://documents/primary%3AMovies%2FMy%20video.mkv"))
        assertEquals("Video", localVideoTitle("content://documents/"))
    }
}
