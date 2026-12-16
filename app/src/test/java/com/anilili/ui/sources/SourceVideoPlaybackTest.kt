package com.anilili.ui.sources

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.settings.DefaultQuality
import com.anilili.playback.LocalStreamProxy
import java.io.IOException
import okhttp3.Headers
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceVideoPlaybackTest {
    @After fun close() { LocalStreamProxy.shutdown() }
    private fun source(quality: String = "1080p", audio: SourceVideoAudio = SourceVideoAudio.SUB,
        container: SourceVideoContainer = SourceVideoContainer.HLS, skew: Double? = null,
        subtitles: List<SourceVideoSubtitle> = emptyList()) = SourceVideoSource("https://video.example/play?token=private", quality,
        "Mirror", container, Headers.Builder().add("Authorization", "private").build(), audio, "ja", subtitles, skew, 30.0)

    @Test fun explicitQualityAndAudioChooseTheClosestSupportedVariant() {
        val variants = listOf(source("720p"), source("1080"), source("480p"), source("1080p", SourceVideoAudio.DUB),
            source("2160p", container = SourceVideoContainer.UNKNOWN), source("2160p", skew = 1.0,
                subtitles = listOf(SourceVideoSubtitle("https://subtitles.example/a.ass", "en", null, null, "ass", true))))
        assertEquals(1, initialSourceVideo(variants, DefaultQuality.P1080, false))
        assertEquals(0, initialSourceVideo(variants, DefaultQuality.P720, false))
        assertEquals(2, initialSourceVideo(variants, DefaultQuality.P360, false))
        assertEquals(3, initialSourceVideo(variants, DefaultQuality.P1080, true))
        assertEquals(0, initialSourceVideo(variants, DefaultQuality.AUTO, false))
        assertNull(initialSourceVideo(listOf(variants[4], variants[5]), DefaultQuality.AUTO, false))
    }

    @Test fun realNativeMetadataHasPositiveContainerAndOpaqueDefaultCaptionReferences() {
        val captions = listOf(SourceVideoSubtitle("https://subtitles.example/one.vtt", "ja", "Japanese", null, null, false),
            SourceVideoSubtitle("https://subtitles.example/two", "en", "English", "Official", "SRT", true,
                Headers.Builder().add("Cookie", "subtitle-private-fixture").build()))
        for ((container, type) in listOf(SourceVideoContainer.HLS to "hls", SourceVideoContainer.DASH to "dash", SourceVideoContainer.MP4 to "mp4")) {
            val original = source(container = container, subtitles = captions)
            val media = sourceVideoMedia(original, SourceVideoTransport(original, {}))
            try {
                assertEquals(type, media.stream.type); assertEquals(1080, media.stream.height)
                assertTrue(media.stream.headers.isEmpty()); assertNull(media.stream.referer)
                assertTrue(media.stream.url.startsWith("http://127.0.0.1:")); assertFalse(media.stream.url.contains("private"))
                assertTrue(LocalStreamProxy.ownsSourceUri(media.session.key, media.stream.url))
                assertEquals(listOf("en", "ja"), media.subtitles.map { it.language })
                assertEquals("English · Official", media.subtitles.first().label)
                assertEquals("application/x-subrip", media.subtitles.first().mimeType)
                assertTrue(media.subtitles.all { LocalStreamProxy.ownsSourceUri(media.session.key, it.url) && it.headers.isEmpty() })
            } finally { media.close() }
            assertFalse(LocalStreamProxy.ownsSourceUri(media.session.key, media.stream.url))
        }
    }

    @Test fun unsupportedAndRetiredSourcesNeverPublishUnguardedFallbacks() {
        val badCaption = SourceVideoSubtitle("https://subtitles.example/caption", "en", null, null, "unsupported", true)
        val ass = SourceVideoSubtitle("https://subtitles.example/a.ass", "en", null, null, "ass", true)
        assertTrue(sourceVideoSupported(source(skew = 2.0)))
        assertTrue(sourceVideoSupported(source(skew = 2.0, subtitles = listOf(SourceVideoSubtitle("https://subtitles.example/a.vtt", "en", null, null, "vtt", true)))))
        for (original in listOf(source(container = SourceVideoContainer.TORRENT), source(skew = 2.0, subtitles = listOf(ass)), source(subtitles = listOf(badCaption)))) {
            assertFalse(sourceVideoSupported(original))
            val transport = SourceVideoTransport(original, {})
            try { sourceVideoMedia(original, transport); fail("Unsupported source published") }
            catch (failure: IOException) { assertEquals("Source playback unavailable", failure.message); assertNull(failure.cause) }
            try { transport.requireCurrent(); fail("Failed source retained transport") } catch (_: IOException) { }
        }
        val original = source()
        try { sourceVideoMedia(original, SourceVideoTransport(original, { error("private account") })); fail("Retired account published") }
        catch (failure: IOException) { assertEquals("Source playback unavailable", failure.message); assertNull(failure.cause) }
    }
}
