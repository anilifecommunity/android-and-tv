package com.anilili.playback

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.ui.sources.sourceVideoMedia
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.Headers
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceVideoPlaybackTest {
    private val installation = InstalledExtensionSource("a".repeat(64), "https://source.example/", "quickjs:fixture",
        "Fixture", "1", 1, "b".repeat(64), 1, true, null)
    private fun video(id: String, privateSession: Boolean = false): SourceVideoState {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.TV, source.mediaKey(MediaKind.TV), emptyList(), sourceRef = source)
        val unit = SourceMediaUnit("profile", "d".repeat(64), ref, id, "private-$id", "Episode", "1", 1, null, null, null, null, null, null)
        val stream = SourceVideoSource("https://video.example/$id.m3u8", "1080p", null, SourceVideoContainer.HLS,
            Headers.headersOf(), SourceVideoAudio.SUB, null, emptyList(), null, null)
        val result = SourceVideoResult(listOf(stream), SourceResourceAuthority(installation, "profile", "c".repeat(64), "d".repeat(64)))
        return SourceVideoState(unit, result, 0, sourceVideoMedia(stream, SourceVideoTransport(stream, {})),
            AccountScope("profile", null), "profile" to 1L, 0, "Title", privateSession)
    }
    @After fun close() { LocalStreamProxy.shutdown() }

    @Test fun serviceClockSavesWithoutAScreenAndRestoreChecksAuthorityAndOwner() = runTest {
        val video = video("one")
        var measurement = Triple(video.media.stream.url, 1234L, 9876L)
        var allowed = true
        var privateMode = false
        val saved = mutableListOf<Triple<Long, Long, Boolean>>()
        val disposed = mutableListOf<SourceVideoState>()
        val owner = SourceVideoPlayback(backgroundScope, { "profile" to 1L }, { check(allowed) },
            { _, position, duration, hidden -> saved += Triple(position, duration, hidden) }, { privateMode },
            { measurement }, { disposed += it; it.media.close() })
        owner.adopt(video, null, listOf(video.unit))
        runCurrent()
        assertEquals(Triple(1234L, 9876L, false), saved.last())
        val pausedWrites = saved.size
        advanceTimeBy(5_000); runCurrent()
        assertEquals(pausedWrites, saved.size)
        assertNull(owner.restore("f".repeat(64)))
        assertSame(video, owner.restore(installation.ownerKey)?.video)
        privateMode = true
        measurement = Triple(video.media.stream.url, 2345L, 9876L)
        advanceTimeBy(1000); runCurrent(); owner.flush()?.await()
        assertEquals(Triple(2345L, 9876L, true), saved.last())
        owner.position(video, "https://unowned.example/", 9999, 9999)
        owner.flush()?.await()
        assertEquals(2345L, saved.last().first)
        allowed = false
        assertNull(owner.restore(installation.ownerKey))
        runCurrent()
        assertNull(owner.state.value)
        assertEquals(listOf(video), disposed)
    }

    @Test fun failedFinalWriteCanBeRetriedOrExplicitlyDiscardedWithoutReSaving() = runTest {
        val first = video("first", privateSession = true)
        val second = video("second")
        var writeFails = true
        var writes = 0
        var measurement = Triple(first.media.stream.url, 4000L, 9000L)
        val disposed = mutableListOf<SourceVideoState>()
        val owner = SourceVideoPlayback(backgroundScope, { "profile" to 1L }, {},
            { video, _, _, hidden -> writes++; if (video === first) assertTrue(hidden); check(!writeFails) },
            { false }, { measurement }, { disposed += it; it.media.close() })
        owner.adopt(first, null, listOf(first.unit))
        runCurrent()
        try { owner.flush()?.await(); fail("Write should fail") } catch (_: IllegalStateException) { }
        assertTrue(owner.saveFailed.value)
        writeFails = false
        owner.flush()?.await()
        assertFalse(owner.saveFailed.value)
        owner.adopt(second, null, listOf(second.unit))
        measurement = Triple(second.media.stream.url, 5000L, 9000L)
        runCurrent()
        assertEquals(listOf(first), disposed)
        writeFails = true
        owner.position(second, measurement.first, measurement.second, measurement.third)
        try { owner.flush()?.await(); fail("Write should fail") } catch (_: IllegalStateException) { }
        owner.discardPending()
        val before = writes
        owner.release(second, savePosition = false)
        runCurrent()
        assertEquals(before, writes)
        assertEquals(listOf(first, second), disposed)
        assertNull(owner.state.value)
    }

    @Test fun profileChangeRetiresTheSessionAndDropsQueuedForeignProgress() = runTest {
        val video = video("profile")
        var stamp = "profile" to 1L
        var writes = 0
        val owner = SourceVideoPlayback(backgroundScope, { stamp }, {}, { _, _, _, _ -> writes++ }, { false },
            { Triple(video.media.stream.url, 1000L, 2000L) }, { it.media.close() })
        owner.adopt(video, null, listOf(video.unit))
        stamp = "other" to 2L
        runCurrent()
        assertNull(owner.state.value)
        assertEquals(0, writes)
        assertFalse(LocalStreamProxy.ownsSourceUri(video.media.session.key, video.media.stream.url))
    }
}
