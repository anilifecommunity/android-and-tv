package com.anilili.data.extensions

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceVideoResultsTest {
    private fun video(extra: JsonObject = JsonObject(emptyMap())) = JsonObject(buildJsonObject {
        put("url", "https://video.example/master.m3u8?token=private-video")
        put("quality", "1080p"); put("label", "Main mirror"); put("container", "hls"); put("kind", "dub"); put("audioLang", "ja")
        put("headers", buildJsonObject { put("Referer", "https://source.example/title"); put("Cookie", "private-cookie") })
        put("subtitles", buildJsonArray { add(buildJsonObject {
            put("url", "https://subtitle.example/track.vtt?token=private-caption"); put("lang", "en"); put("label", "English")
            put("providerName", "Fixture"); put("format", "vtt"); put("default", true)
        }) })
        put("subtitleSkewSeconds", -2.5); put("subtitleSkewAfterSeconds", 90.25)
    } + extra)
    private suspend fun decode(value: JsonObject) = decodeSourceVideoSources(JsonArray(listOf(value))).single()

    @Test fun serializedVideoMetadataPreservesOrderDuplicatesHeadersAudioAndSubtitleOffsets() = runBlocking<Unit> {
        val row = video()
        val all = decodeSourceVideoSources(JsonArray(listOf(row, row)))
        assertEquals(2, all.size)
        val source = all.first(); assertEquals(SourceVideoContainer.HLS, source.container); assertEquals(SourceVideoAudio.DUB, source.audio)
        assertEquals("1080p", source.quality); assertEquals("Main mirror", source.label); assertEquals("ja", source.audioLanguage)
        assertEquals("private-cookie", source.headers["Cookie"]); assertEquals(-2.5, source.subtitleSkewSeconds!!, 0.0)
        assertEquals(90.25, source.subtitleSkewAfterSeconds!!, 0.0)
        val subtitle = source.subtitles.single(); assertTrue(subtitle.isDefault); assertEquals("vtt", subtitle.format)
        assertEquals("en", subtitle.language); assertEquals("English · Fixture", subtitle.displayLabel)
        assertFalse(source.toString().contains("private")); assertFalse(subtitle.toString().contains("private"))
    }

    @Test fun unknownEnumsDefaultsAndTorrentReferencesRetainMetadataWithoutNativePrivileges() = runBlocking<Unit> {
        val unknown = decode(buildJsonObject { put("url", "https://video.example/video.mp4"); put("container", "future"); put("kind", "future")
            put("proxyUrl", "file:///private/secret"); put("drmKey", "private-secret"); put("torrentFileIndex", 1) })
        assertEquals(SourceVideoContainer.UNKNOWN, unknown.container); assertEquals(SourceVideoAudio.UNKNOWN, unknown.audio)
        assertTrue(unknown.subtitles.isEmpty()); assertEquals(0, unknown.headers.size); assertNull(unknown.subtitleSkewSeconds)
        val magnet = decode(buildJsonObject { put("url", "magnet:?xt=urn:btih:" + "a".repeat(40)); put("container", "torrent"); put("kind", "raw") })
        assertEquals(SourceVideoContainer.TORRENT, magnet.container); assertEquals(SourceVideoAudio.RAW, magnet.audio)
        assertTrue(magnet.url.startsWith("magnet:"))
        assertTrue(decodeSourceVideoSources(JsonArray(emptyList())).isEmpty())
    }

    @Test fun invalidUrlsHeadersTypesTimingAndBoundsFailWithoutLeakingPrivateDetails() = runBlocking<Unit> {
        val bad = mutableListOf<JsonObject>()
        for (address in listOf("file:///private/secret", "http://video.example/movie.mp4", "https://127.0.0.1/video", "https://user:secret@video.example/video", "https://video.example:444/video", "https://video.example/video#fragment"))
            bad += buildJsonObject { put("url", address) }
        bad += buildJsonObject { put("headers", buildJsonObject { put("Host", "private-secret") }) }
        bad += buildJsonObject { put("headers", buildJsonObject { put("Cookie", "private\nsecret") }) }
        bad += buildJsonObject { put("headers", buildJsonObject { put("Number", 1) }) }
        bad += buildJsonObject { put("subtitleSkewSeconds", "private-secret") }
        bad += buildJsonObject { put("subtitleSkewSeconds", 86401) }
        bad += buildJsonObject { put("subtitleSkewAfterSeconds", -1) }
        bad += buildJsonObject { put("quality", true) }
        bad += buildJsonObject { put("subtitles", buildJsonArray { add(buildJsonObject { put("url", "https://subtitle.example/a"); put("lang", "en"); put("default", "true") }) }) }
        for (extra in bad) {
            try { decode(video(extra)); fail("Malformed source accepted") }
            catch (error: InvalidSourceVideoResult) {
                generateSequence<Throwable>(error) { it.cause }.take(8).forEach {
                    assertTrue(it is InvalidSourceVideoResult); assertEquals("Source returned invalid video content", it.message)
                }
            }
        }
        try { decodeSourceVideoSources(JsonArray(List(501) { video() })); fail("Unbounded sources") } catch (_: InvalidSourceVideoResult) { }
        try { decode(video(buildJsonObject { put("subtitles", JsonArray(List(257) { buildJsonObject { put("url", "https://subtitle.example/a"); put("lang", "en") } })) })); fail("Unbounded subtitle tracks") }
        catch (_: InvalidSourceVideoResult) { }
        val manyTracks = buildJsonObject { put("subtitles", JsonArray(List(256) { buildJsonObject { put("url", "https://subtitle.example/a"); put("lang", "en") } })) }
        try { decodeSourceVideoSources(JsonArray(List(8) { video(manyTracks) })); fail("Unbounded total subtitles") } catch (_: InvalidSourceVideoResult) { }
    }
}
