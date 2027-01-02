package com.anilili.playback

import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubtitlePrefetchTest {
    @get:Rule val temporary = TemporaryFolder()
    private val stream = StreamItem(
        "https://video.invalid/ep.m3u8", "hls", null, "sub", "https://video.invalid/watch", true, null, null,
        headers = mapOf("Authorization" to "video-only"),
    )
    private val en = EpisodeDownloadSubtitle(
        "https://text.invalid/en.srt", "English", "en",
        referer = "https://text.invalid/view", headers = mapOf("X-Track" to "yes"),
    )
    private val es = EpisodeDownloadSubtitle("https://video.invalid/es.srt", "Spanish", "es")
    private val episode = EpisodeDownloadMetadata(
        12, "Title", "7", provider = "example", category = "sub", variant = "ssub",
        subtitles = listOf(en, es),
    )
    private val body = "1\n00:00:00,000 --> 00:00:04,000\nSample\n".toByteArray()

    @Test fun openingWithoutPlayerReadsFetchesAllTracksOnceAndDownloadsReuseThem() = runBlocking<Unit> {
        val directory = temporary.newFolder()
        val cache = PlaybackSubtitleCache(directory)
        val calls = mutableListOf<String>()
        repeat(2) {
            prefetchSubtitleFiles(cache, episode.copy(subtitles = listOf(en, es, en)), stream, "Agent", { true }) { url, headers ->
                calls += url
                if (url == en.url) {
                    assertEquals("https://text.invalid/view", headers["Referer"])
                    assertEquals("yes", headers["X-Track"])
                    assertFalse("Authorization" in headers)
                } else assertEquals("video-only", headers["Authorization"])
                body
            }
        }
        assertEquals(listOf(en.url, es.url), calls)
        val reopened = PlaybackSubtitleCache(directory)
        val queued = reopened.supplement(episode.copy(subtitles = emptyList()))
        val download = OfflineSubtitleRecovery(queued, reopened, "Agent", { error("unexpected refresh") }) { _, _ ->
            error("already downloaded")
        }
        assertEquals(2, queued.subtitles.size)
        queued.subtitles.forEach { assertArrayEquals(body, download.obtain(it).bytes) }
    }

    @Test fun explicitDownloadWaitsForActiveTrackThenReusesIt() = runBlocking<Unit> {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val prefetch = async {
            prefetchSubtitleFiles(cache, episode.copy(subtitles = listOf(en)), stream, "Agent", { true }) { _, _ ->
                started.complete(Unit)
                release.await()
                body
            }
        }
        started.await()
        val download = async(start = CoroutineStart.UNDISPATCHED) {
            withSubtitleFetch(episode, en) {
                OfflineSubtitleRecovery(episode, cache, "Agent", { null }) { _, _ -> error("duplicate fetch") }.obtain(en)
            }
        }
        assertFalse(download.isCompleted)
        release.complete(Unit)
        prefetch.await()
        assertArrayEquals(body, download.await().bytes)
    }

    @Test fun rejectionDoesNotDropOtherLanguagesAndLateTracksAreFetched() = runBlocking<Unit> {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        prefetchSubtitleFiles(cache, episode, stream, "Agent", { true }) { url, _ ->
            if (url == en.url) throw SubtitleHttpError(404)
            body
        }
        assertNull(cache.read(episode, en))
        assertArrayEquals(body, cache.read(episode, es))
        var count = 0
        prefetchSubtitleFiles(cache, episode, stream, "Agent", { true }) { url, _ ->
            count++
            assertEquals(en.url, url)
            body
        }
        assertEquals(1, count)
        assertArrayEquals(body, cache.read(episode, en))
    }

    @Test fun neverPrefetchDisabledLocalEmbeddedOrSegmentedTracks() = runBlocking<Unit> {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        val local = listOf("content://a/local", "file:///tmp/en.srt", "http://127.0.0.1:3221/token",
            "https://text.invalid/master.m3u8?key=value").mapIndexed { i, url -> en.copy(url = url, label = "track$i") }
        var count = 0
        val fetch: suspend (String, Map<String, String>) -> ByteArray = { _, _ -> count++; body }
        prefetchSubtitleFiles(cache, episode.copy(subtitles = local), stream, "Agent", { true }, fetch)
        prefetchSubtitleFiles(cache, episode, stream.copy(type = "embed"), "Agent", { true }, fetch)
        prefetchSubtitleFiles(cache, episode, stream, "Agent", { false }, fetch)
        assertEquals(0, count)
    }

    @Test fun cancellationOrRateLimitStopsTheRemainingRequests() = runBlocking<Unit> {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        var requests = 0
        prefetchSubtitleFiles(cache, episode, stream, "Agent", { true }) { _, _ ->
            requests++
            throw SubtitleHttpError(429)
        }
        assertEquals(1, requests)
        val result = runCatching {
            prefetchSubtitleFiles(cache, episode, stream, "Agent", { true }) { _, _ ->
                requests++
                throw CancellationException()
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(2, requests)
        assertNull(cache.read(episode, en))
    }

    @Test fun immediateOrBulkXfdmDownloadsResolveDelayedTracksWithoutPlayer() = runBlocking<Unit> {
        val pending = episode.copy(provider = "xfdm", variant = "sub", subtitles = emptyList())
        var calls = 0
        val borrow: suspend (Int, Int) -> List<SubtitleItem> = { id, number ->
            calls++
            assertEquals(12, id)
            assertEquals(7, number)
            listOf(SubtitleItem(en.url, en.label, en.language, headers = en.headers, referer = en.referer))
        }
        val result = downloadSubtitleInventory(pending, borrow)
        assertEquals(listOf(en), result.subtitles)
        for (skip in listOf(result, pending.copy(episodeNumber = "7.5"), pending.copy(hardSubsOnly = true),
            pending.copy(category = "dub", variant = "dub"), pending.copy(provider = "other"))) {
            assertEquals(skip, downloadSubtitleInventory(skip, borrow))
        }
        assertEquals(1, calls)
        assertEquals(pending, downloadSubtitleInventory(pending, { _, _ -> throw IOException() }))
    }

    @Test fun emptySoftSubResponseCanBeRepairedOnlyFromSameSource() = runBlocking<Unit> {
        val missing = episode.copy(subtitles = emptyList(), headers = stream.headers)
        val repaired = downloadSubtitleInventory(missing, resolve = { episode })
        assertEquals(episode.subtitles, repaired.subtitles)
        assertEquals(stream.headers, repaired.headers)
        for (wrong in listOf(episode.copy(provider = "other"), episode.copy(episodeNumber = "8"),
            episode.copy(variant = "dub"), episode.copy(anilistId = 22))) {
            assertEquals(missing, downloadSubtitleInventory(missing, resolve = { wrong }))
        }
    }
}
