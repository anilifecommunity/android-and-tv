package com.anilili.playback

import android.app.Application
import androidx.media3.common.MediaItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The cast gate, stated as a test.
 *
 * Real API22/API35 URI handling keeps local grants out of receiver requests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CastStreamRoutingTest {
    private val network = MediaItem.fromUri("https://example.com/video.mp4")

    /** The ordinary case, and the only one that may reach a receiver. */
    @Test
    fun `a plain queue can be cast`() {
        assertTrue(CastStreamRouting.canCastQueue(listOf(network), playlistKey = null))
    }

    @Test fun `source owned playback cannot leave its native resource guard`() {
        val relay = MediaItem.fromUri("http://127.0.0.1:32123/" + "a".repeat(32))
        for (item in listOf(network, relay)) {
            assertFalse(CastStreamRouting.canCastQueue(listOf(item), playlistKey = null, sourceProxyKey = "session"))
        }
        assertTrue(CastStreamRouting.canCastQueue(listOf(network), playlistKey = null, sourceProxyKey = null))
    }

    /**
     * ReAnime. Its playlists arrive XOR'd and are decoded by [FlixcloudPlaylistDataSource] on this
     * device; a receiver fetching the same address gets bytes it cannot read. Measured from the
     * 2026-09-20 report, where casting it was offered, accepted, and refused by the receiver in
     * 896ms with no reason given.
     */
    @Test
    fun `a keyed playlist cannot be cast`() {
        assertFalse(CastStreamRouting.canCastQueue(listOf(network), playlistKey = "3f9c1a"))
    }

    /** UniqueStream states its key the same way, through a marker rather than the key itself. */
    @Test
    fun `a uniquestream marker cannot be cast`() {
        assertFalse(
            CastStreamRouting.canCastQueue(
                listOf(network),
                playlistKey = "uniquestream:d1613c81cb351cf5a3394ddc8f7c0cac",
            ),
        )
    }

    /**
     * An embed source plays in a WebView, so this service's player holds nothing — there are no
     * addresses to hand over, and a receiver given an empty queue sits at IDLE saying nothing.
     */
    @Test
    fun `an empty queue cannot be cast`() {
        assertFalse(CastStreamRouting.canCastQueue(emptyList(), playlistKey = null))
    }

    @Test
    fun `local files URI grants and incomplete items never reach a receiver`() {
        assertFalse(CastStreamRouting.canCastQueue(listOf(MediaItem.EMPTY), playlistKey = null))
        for (uri in listOf("file:///storage/emulated/0/Movies/a.mp4", "content://media/external/video/42", "data:video/mp4,x")) {
            val local = MediaItem.fromUri(uri)
            assertFalse(CastStreamRouting.canCastQueue(listOf(local), playlistKey = null))
            assertFalse(CastStreamRouting.canCastQueue(listOf(network, local), playlistKey = null))
        }
    }
}
