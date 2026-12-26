package com.anilili.playback

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.data.settings.DefaultQuality
import com.anilili.ui.sources.sourceVideoMedia
import com.anilili.ui.sources.sourceVideoCaptions
import com.anilili.ui.sources.initialSourceVideo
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
    private fun video(id: String, privateSession: Boolean = false, quality: String = "1080p", requestedQuality: DefaultQuality = DefaultQuality.AUTO): SourceVideoState {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.TV, source.mediaKey(MediaKind.TV), emptyList(), sourceRef = source)
        val unit = SourceMediaUnit("profile", "d".repeat(64), ref, id, "private-$id", "Episode", "1", 1, null, null, null, null, null, null)
        val stream = SourceVideoSource("https://video.example/$id.m3u8", quality, null, SourceVideoContainer.HLS,
            Headers.headersOf(), SourceVideoAudio.SUB, null, emptyList(), null, null)
        val result = SourceVideoResult(listOf(stream), SourceResourceAuthority(installation, "profile", "c".repeat(64), "d".repeat(64)))
        return SourceVideoState(unit, result, 0, sourceVideoMedia(stream, SourceVideoTransport(stream, {})),
            AccountScope("profile", null), "profile" to 1L, 0, "Title", privateSession, requestedQuality = requestedQuality)
    }
    @After fun close() { LocalStreamProxy.shutdown() }

    @Test fun aFailedHandoffCannotOverwriteTheDestinationUntilItHasPicture() = runTest {
        val old = video("old")
        val next = video("new")
        val writes = mutableListOf<Pair<String, Long>>()
        val owner = SourceVideoPlayback(backgroundScope, { "profile" to 1L }, {},
            { item, position, _, _ -> writes += item.unit.unitId to position }, { false },
            { null }, { it.media.close() })
        owner.adopt(old, null, listOf(old.unit))
        owner.position(old, old.media.stream.url, 872000, 1500000, final = true)
        runCurrent()
        assertEquals("old" to 872000L, writes.last())
        writes.clear()
        owner.adopt(next, null, listOf(next.unit), recovery = true, automatic = true)
        assertTrue(owner.arrivedAutomatically(next))
        owner.pictureReady(old)
        owner.position(next, next.media.stream.url, 0, 0, final = true)
        runCurrent()
        assertTrue(writes.isEmpty())
        owner.pictureReady(next)
        owner.position(next, next.media.stream.url, 873000, 1500000, final = true)
        runCurrent()
        assertEquals(listOf("new" to 873000L), writes.distinct())
        owner.release(next)
        assertFalse(owner.arrivedAutomatically(next))
    }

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

    @Test fun settingsHandoffPausesAndSavesTheExactPositionBeforeReleasingTransport() = runTest {
        val video = video("settings")
        val events = mutableListOf<String>()
        var position = 1234L
        var failSave = true
        val owner = SourceVideoPlayback(backgroundScope, { "profile" to 1L }, {},
            { saved, at, _, _ ->
                assertSame(video, saved); assertEquals(position, at)
                check(!failSave) { "fixture durable save failed" }; events += "saved:$at"
            }, { false }, { Triple(video.media.stream.url, position, 9000L) },
            { assertSame(video, it); events += "disposed"; it.media.close() },
            pause = { assertEquals(video.media.session.key, it); events += "paused" })
        owner.adopt(video, null, listOf(video.unit))
        runCurrent()
        assertTrue(runCatching { owner.quiesceForSettings() }.isFailure)
        assertSame(video, owner.state.value?.video); assertEquals(listOf("paused"), events)
        position = 2345L; failSave = false
        owner.quiesceForSettings()
        assertNull(owner.state.value)
        assertEquals(listOf("paused", "paused"), events.take(2))
        assertEquals("disposed", events.last())
        val finalWrites = events.drop(2).dropLast(1)
        assertTrue(finalWrites.isNotEmpty()); assertTrue(finalWrites.all { it == "saved:2345" })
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

    private fun variant(source: SourceVideoSource, quality: String = source.quality!!, subtitles: List<SourceVideoSubtitle> = source.subtitles) =
        SourceVideoSource(if (quality == source.quality) source.url else "https://video.example/$quality.m3u8", quality, source.label,
            source.container, source.headers, source.audio, source.audioLanguage, subtitles, source.subtitleSkewSeconds, source.subtitleSkewAfterSeconds)

    @Test fun lateCaptionsAndPreferredQualityKeepExactUnitAccountAndCurrentPosition() = runTest {
        val video = video("progressive", quality = "720p", requestedQuality = DefaultQuality.P1080)
        val low = video.result.sources.single()
        val saved = mutableListOf<Pair<SourceVideoState, Long>>()
        val owner = SourceVideoPlayback(backgroundScope, { video.stamp }, {}, { state, position, _, _ -> saved += state to position }, { false },
            clock = { Triple(video.media.stream.url, 4567L, 9000L) }, dispose = { it.media.close() },
            preferred = { initialSourceVideo(it.result.sources, it.requestedQuality, it.preferredDub) },
            prepareVariant = { state, index -> state.result.sources[index].let { sourceVideoMedia(it, SourceVideoTransport(it, {})) } },
            captions = { sourceVideoCaptions(it.result.sources[it.selected], it.media.session) }, playIntent = { false })
        owner.adopt(video, null, listOf(video.unit)); runCurrent()
        val subtitles = listOf(SourceVideoSubtitle("https://captions.example/en.vtt", "en", null, null, "vtt", true))
        val captioned = variant(low, subtitles = subtitles)
        video.result.update(SourceVideoResult(listOf(captioned), video.result.authority))
        advanceTimeBy(1001); runCurrent()
        assertSame(video, owner.state.value!!.video)
        assertEquals(1, video.media.subtitles.size)
        assertTrue(LocalStreamProxy.ownsSourceUri(video.media.session.key, video.media.subtitles.single().url))
        video.result.update(SourceVideoResult(listOf(captioned, variant(low, "1080p", subtitles)), video.result.authority))
        advanceTimeBy(1000); runCurrent()
        val upgraded = owner.state.value!!.video
        assertEquals(1, upgraded.selected); assertEquals(4567L, upgraded.startMs)
        assertEquals(false, upgraded.resumePlayWhenReady)
        assertSame(video.unit, upgraded.unit); assertSame(video.result, upgraded.result)
        assertEquals(video.account, upgraded.account); assertSame(video.origin, upgraded.origin)
        assertFalse(LocalStreamProxy.ownsSourceUri(video.media.session.key, video.media.stream.url))
        assertTrue(saved.any { it.first.unit === video.unit && it.second == 4567L })
        owner.release(upgraded, savePosition = false)
    }

    @Test fun manualChoiceDuringLatePreparationWinsAndClosesOnlyTheUnusedVariant() = runTest {
        val video = video("manual", quality = "720p", requestedQuality = DefaultQuality.P1080)
        val low = video.result.sources.single()
        val preparing = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>()
        var candidate: SourceVideoMedia? = null
        val owner = SourceVideoPlayback(backgroundScope, { video.stamp }, {}, { _, _, _, _ -> }, { false },
            clock = { null }, dispose = { it.media.close() },
            preferred = { initialSourceVideo(it.result.sources, it.requestedQuality, false) },
            prepareVariant = { state, index ->
                preparing.complete(Unit); proceed.await()
                state.result.sources[index].let { sourceVideoMedia(it, SourceVideoTransport(it, {})) }.also { candidate = it }
            })
        owner.adopt(video, null, listOf(video.unit)); runCurrent()
        video.result.update(SourceVideoResult(listOf(low, variant(low, "1080p")), video.result.authority))
        advanceTimeBy(1001); runCurrent(); assertTrue(preparing.isCompleted)
        video.selectManually(); proceed.complete(Unit); runCurrent()
        assertSame(video, owner.state.value!!.video)
        assertTrue(LocalStreamProxy.ownsSourceUri(video.media.session.key, video.media.stream.url))
        val unused = requireNotNull(candidate)
        assertFalse(LocalStreamProxy.ownsSourceUri(unused.session.key, unused.stream.url))
        owner.release(video, savePosition = false)
    }

    @Test fun failedLateVariantKeepsWorkingMediaAndDoesNotRetryEveryPlaybackTick() = runTest {
        val video = video("partial", quality = "720p", requestedQuality = DefaultQuality.P1080)
        val low = video.result.sources.single()
        var attempts = 0
        val owner = SourceVideoPlayback(backgroundScope, { video.stamp }, {}, { _, _, _, _ -> }, { false },
            clock = { null }, dispose = { it.media.close() },
            preferred = { initialSourceVideo(it.result.sources, it.requestedQuality, false) },
            prepareVariant = { _, _ -> attempts++; error("Unavailable variant") })
        owner.adopt(video, null, listOf(video.unit)); runCurrent()
        video.result.update(SourceVideoResult(listOf(low, variant(low, "1080p")), video.result.authority))
        advanceTimeBy(5001); runCurrent()
        assertEquals(1, attempts)
        assertSame(video, owner.state.value!!.video)
        assertTrue(LocalStreamProxy.ownsSourceUri(video.media.session.key, video.media.stream.url))
        owner.release(video, savePosition = false)
    }
}
