package com.anilili.playback

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OfflineSubtitleRecoveryTest {
    private val english = EpisodeDownloadSubtitle("https://example.invalid/1", "English", "en")
    private val french = EpisodeDownloadSubtitle("https://example.invalid/2", "French", "fr")
    private val metadata = EpisodeDownloadMetadata(
        1, "Series", "1", provider = "A", category = "sub", variant = "ssub",
        subtitles = listOf(english, french), referer = "https://example.invalid/watch",
    )
    private val srt = "1\n00:00:00,111 --> 00:00:01,000\nHello\n".encodeToByteArray()

    @Test fun expiredTracksShareOneProviderRefreshAndUseNewUrlsAndHeaders() = runBlocking<Unit> {
        var refreshes = 0
        val recovery = OfflineSubtitleRecovery(metadata, null, "Agent", refresh = {
            refreshes++
            it.copy(subtitles = it.subtitles.map { track ->
                track.copy(url = track.url + "?renewed", headers = mapOf("X-Updated" to "yes"))
            })
        }) { address, headers ->
            if (!address.endsWith("?renewed")) throw SubtitleHttpError(404)
            assertEquals("yes", headers["X-Updated"])
            srt
        }
        assertEquals("srt", recovery.obtain(english).extension)
        assertArrayEquals(srt, recovery.obtain(french).bytes)
        assertEquals(1, refreshes)
    }

    @Test fun wrongServerOrLanguageIsNeverUsedForRecovery() = runBlocking<Unit> {
        for (fresh in listOf(metadata.copy(provider = "B"), metadata.copy(subtitles = listOf(french)))) {
            var attempts = 0
            val recovery = OfflineSubtitleRecovery(metadata, null, "Agent", { fresh }) { _, _ ->
                attempts++
                throw SubtitleHttpError(404)
            }
            assertTrue(runCatching { recovery.obtain(english) }.exceptionOrNull() is IOException)
            assertEquals(1, attempts)
        }
    }

    @Test fun rejectedProfileRetriesWithoutTheVideoReferer() = runBlocking<Unit> {
        var calls = 0
        val recovery = OfflineSubtitleRecovery(metadata, null, "Agent", { error("unexpected refresh") }) { _, headers ->
            calls++
            if ("Referer" in headers) throw SubtitleHttpError(403)
            srt
        }
        assertArrayEquals(srt, recovery.obtain(english).bytes)
        assertEquals(2, calls)
    }

    @Test fun transientFailureRetriesButCancellationAndRateLimitingStop() = runBlocking<Unit> {
        var calls = 0
        val recovery = OfflineSubtitleRecovery(metadata, null, "Agent", { error("unexpected refresh") }) { _, _ ->
            when (++calls) {
                1 -> throw IOException("connection interrupted")
                2 -> srt
                3 -> throw CancellationException()
                else -> throw SubtitleHttpError(429)
            }
        }
        assertArrayEquals(srt, recovery.obtain(english).bytes)
        assertTrue(runCatching { recovery.obtain(english) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { recovery.obtain(english) }.exceptionOrNull() is SubtitleHttpError)
        assertEquals(4, calls)
    }

    @Test fun subtitleValidationAndNamingFollowTheActualTrack() {
        val cases = mapOf(
            "WEBVTT\n\n00:00.000 --> 00:03.000\nText" to "vtt",
            "[Events]\nDialogue: 0,0:00:01.23,0:00:05.00,Default,,0,0,0,,Hi" to "ass",
            """<tt><body><p begin="00:01" end="00:02">Hi</p></body></tt>""" to "ttml",
        )
        cases.forEach { (input, ext) -> assertEquals(ext, subtitlePayload(input.toByteArray(), "en").extension) }
        for (bad in listOf("", "WEBVTT\n", "<html>login required</html>", "Access denied", "#EXTM3U")) {
            assertTrue(runCatching { subtitlePayload(bad.toByteArray(), "en") }.exceptionOrNull() is IOException)
        }
        val directory = java.nio.file.Files.createTempDirectory("subtitle-test").toFile()
        val track = english.copy(fileName = "opaque.vtt")
        val file = java.io.File(directory, track.storageName("srt"))
        try {
            file.createNewFile()
            assertNull(track.savedFile(directory))
            file.writeBytes(srt)
            assertEquals("srt", track.savedFile(directory)?.extension)
        } finally {
            file.delete()
            directory.delete()
        }
    }
}
