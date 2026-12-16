package com.anilili.playback

import android.app.Application
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.*
import androidx.media3.exoplayer.upstream.Allocator
import com.anilili.data.extensions.*
import com.anilili.ui.sources.sourceVideoMedia
import okhttp3.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceCompositionTest {
    private val media = mutableListOf<SourceVideoMedia>()
    @After fun close() { media.forEach { it.close() }; LocalStreamProxy.shutdown() }
    private val headers = Headers.Builder().add("Authorization", "private-fixture").build()
    private fun source(audio: Boolean = false, parts: Boolean = true, subtitles: Boolean = false) = SourceVideoSource("https://video.example/one.mp4", "1080p", null,
        SourceVideoContainer.MP4, headers, SourceVideoAudio.UNKNOWN, null,
        if (subtitles) listOf(SourceVideoSubtitle("https://subtitles.example/en.vtt", "en", null, null, "vtt", true)) else emptyList(), null, null,
        parts = if (parts) listOf(SourceVideoPart("https://video.example/one.mp4", 2_000_000, headers), SourceVideoPart("https://other.example/two.mp4", 3_000_000, headers)) else emptyList(),
        audioTracks = if (audio) listOf(SourceVideoAudioTrack("https://audio.example/track.m4a", Headers.Builder().add("Cookie", "audio-private-fixture").build())) else emptyList())
    private fun open(source: SourceVideoSource, current: suspend () -> Unit = {}): SourceVideoMedia =
        sourceVideoMedia(source, SourceVideoTransport(source, current)).also(media::add)
    private fun dataSource(): DataSource.Factory = DefaultDataSource.Factory(RuntimeEnvironment.getApplication())

    @Test fun actualMedia3ConcatenationKeepsOneUnitIdentityAndAggregateTimelineWithOpaqueParts() {
        val video = open(source())
        val seen = mutableListOf<MediaItem>(); val base = DefaultMediaSourceFactory(dataSource())
        val delegate = object : MediaSource.Factory by base {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource { seen += mediaItem; return base.createMediaSource(mediaItem) }
        }
        val factory = SourceMediaSourceFactory(delegate, dataSource()) { video.session.key }
        val item = MediaItem.Builder().setMediaId(video.stream.url).setUri(video.stream.url).setMimeType("video/mp4").build()
        val concatenated = factory.createMediaSource(item)
        assertTrue(concatenated is ConcatenatingMediaSource2)
        assertEquals(item.mediaId, concatenated.mediaItem.mediaId); assertEquals(item.localConfiguration!!.uri, concatenated.mediaItem.localConfiguration!!.uri)
        val timeline = requireNotNull(concatenated.initialTimeline)
        assertEquals(1, timeline.windowCount); assertEquals(2, timeline.periodCount)
        assertEquals(5_000_000L, timeline.getWindow(0, Timeline.Window()).durationUs)
        assertEquals(2, seen.size)
        assertTrue(seen.all { LocalStreamProxy.ownsSourceUri(video.session.key, it.localConfiguration!!.uri.toString()) && !it.toString().contains("private-fixture") })
    }

    @Test fun actualFactoryMergesExternalAudioAndModernSubtitlesWithoutDuplicatingPartCaptions() {
        val video = open(source(audio = true, subtitles = true))
        val seen = mutableListOf<MediaItem>(); val base = DefaultMediaSourceFactory(dataSource())
        val delegate = object : MediaSource.Factory by base {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource { seen += mediaItem; return base.createMediaSource(mediaItem) }
        }
        val factory = SourceMediaSourceFactory(delegate, dataSource()) { video.session.key }
        val item = MediaItem.Builder().setUri(video.stream.url).setMediaId(video.stream.url).setMimeType("video/mp4")
            .setSubtitleConfigurations(video.subtitles.map { MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(it.url)).setMimeType("text/vtt").setLanguage("en").build() }).build()
        val merged = factory.createMediaSource(item)
        assertTrue(merged is ConcatenatingMediaSource2); assertEquals(item.mediaId, merged.mediaItem.mediaId)
        assertEquals(4, seen.size); assertTrue(seen.all { it.localConfiguration!!.subtitleConfigurations.isEmpty() })
        assertEquals(listOf(0L, 2000L), seen.filter { it.localConfiguration!!.mimeType == null }.map { it.clippingConfiguration.startPositionMs })
        assertEquals(listOf(2000L, 5000L), seen.filter { it.localConfiguration!!.mimeType == null }.map { it.clippingConfiguration.endPositionMs })
        val composition = LocalStreamProxy.sourceComposition(video.session.key, video.stream.url)!!
        assertEquals(1, composition.audio.size); assertTrue(LocalStreamProxy.ownsSourceUri(video.session.key, composition.audio.single().uri))
    }

    @Test fun changedProfileRetiredSessionOrForeignRootCannotCreateComposedMedia() {
        var valid = true; val video = open(source()) { check(valid) }
        val factory = SourceMediaSourceFactory(DefaultMediaSourceFactory(dataSource()), dataSource()) { video.session.key }
        val item = MediaItem.Builder().setUri(video.stream.url).setMimeType("video/mp4").build()
        assertTrue(runCatching { factory.createMediaSource(MediaItem.fromUri("https://unapproved.example/video")) }.isFailure)
        valid = false; assertTrue(runCatching { factory.createMediaSource(item) }.isFailure)
        valid = true; video.close(); assertTrue(runCatching { factory.createMediaSource(item) }.isFailure)
    }

    @Test fun preparedMultipartAudioAndCaptionsKeepMatchingPeriodsAndOneEpisodeTimeline() {
        val video = open(source(audio = true, subtitles = true))
        val base = DefaultMediaSourceFactory(dataSource())
        val firstPart = LocalStreamProxy.sourceComposition(video.session.key, video.stream.url)!!.parts.first().uri
        // Prepare the real merge/clip/concatenation graph without loading media bytes or codecs.
        val delegate = object : MediaSource.Factory by base {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val duration = when {
                    mediaItem.localConfiguration!!.mimeType == null -> 5_000_000L
                    mediaItem.localConfiguration!!.uri.toString() == firstPart -> 2_000_000L
                    else -> 3_000_000L
                }
                val fake = object : BaseMediaSource() {
                    override fun getMediaItem() = mediaItem
                    override fun prepareSourceInternal(listener: TransferListener?) {
                        refreshSourceInfo(SinglePeriodTimeline(duration, true, false, false, null, mediaItem))
                    }
                    override fun maybeThrowSourceInfoRefreshError() = Unit
                    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod = error("No samples requested")
                    override fun releasePeriod(mediaPeriod: MediaPeriod) = Unit
                    override fun releaseSourceInternal() = Unit
                }
                val clip = mediaItem.clippingConfiguration
                return if (clip.endPositionMs == C.TIME_END_OF_SOURCE) fake else ClippingMediaSource(fake, clip.startPositionMs * 1000, clip.endPositionMs * 1000)
            }
        }
        val root = MediaItem.Builder().setUri(video.stream.url).setMediaId("one-exact-episode").setMimeType("video/mp4")
            .setSubtitleConfigurations(video.subtitles.map { MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(it.url)).setMimeType("text/vtt").build() }).build()
        val composed = SourceMediaSourceFactory(delegate, dataSource()) { video.session.key }.createMediaSource(root)
        var actual: Timeline? = null
        val caller = MediaSource.MediaSourceCaller { _, timeline -> actual = timeline }
        composed.prepareSource(caller, null, PlayerId.UNSET)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            composed.maybeThrowSourceInfoRefreshError()
            val timeline = requireNotNull(actual)
            assertEquals(1, timeline.windowCount)
            assertEquals(2, timeline.periodCount)
            assertEquals(5_000_000L, timeline.getWindow(0, Timeline.Window()).durationUs)
            assertEquals("one-exact-episode", timeline.getWindow(0, Timeline.Window()).mediaItem.mediaId)
        } finally { composed.releaseSource(caller) }
    }

    @Test fun unknownDurationsAndUnownedComponentsCannotInventAResumeTimeline() {
        assertTrue(runCatching { SourceVideoPart("https://video.example/part", 0, headers) }.isFailure)
        assertTrue(runCatching { SourceVideoPart("https://video.example/part", C.TIME_UNSET, headers) }.isFailure)
        val video = open(source(parts = false))
        assertTrue(runCatching { video.session.configureComposition(SourcePlayerComposition(
            listOf(SourcePlayerPart("https://unapproved.example/part", "video/mp4", 1_000_000)), emptyList())) }.isFailure)
    }
}
