package com.anilili.playback

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class PlaybackSubtitleCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val track = EpisodeDownloadSubtitle(
        url = "https://captions.invalid/en.vtt?signature=private-token",
        label = "English", language = "en", mimeType = "text/vtt",
        referer = "https://provider.invalid/private-page",
        headers = mapOf("Authorization" to "Bearer private-credential"),
    )
    private val episode = EpisodeDownloadMetadata(
        anilistId = 1, seriesTitle = "Cowboy Bebop", episodeNumber = "2",
        provider = "server-a", category = "sub", variant = "ssub", subtitles = listOf(track),
    )
    private val vtt = "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nHello!\n".encodeToByteArray()

    /** Exercise the actual Media3 read contract including non-zero destination offsets. */
    private fun play(
        cache: PlaybackSubtitleCache,
        uri: String = track.url,
        body: ByteArray = vtt,
        declared: Long = body.size.toLong(),
        readToEnd: Boolean = true,
    ) {
        val bytes = ByteArrayDataSource(body)
        val upstream = object : DataSource by bytes {
            override fun open(dataSpec: DataSpec): Long {
                bytes.open(dataSpec)
                return declared
            }
        }
        val source = cache.capture(upstream, episode)
        val played = ByteArrayOutputStream()
        try {
            assertEquals(declared, source.open(DataSpec(Uri.parse(uri))))
            val buffer = ByteArray(16)
            while (readToEnd || played.size() < body.size) {
                val n = source.read(buffer, 3, 11)
                if (n < 0) break
                check(n > 0)
                played.write(buffer, 3, n)
            }
        } finally {
            source.close()
        }
        assertArrayEquals(body, played.toByteArray())
    }

    @Test fun fullPlaybackSurvivesRestartAndSignedUrlRotationWithoutSavingSecrets() {
        val directory = temporary.newFolder()
        play(PlaybackSubtitleCache(directory), readToEnd = false)
        val reopened = PlaybackSubtitleCache(directory)
        val fresh = track.copy(url = "https://captions.invalid/en.vtt?signature=renewed")
        val resolved = episode.copy(subtitles = listOf(fresh))
        assertArrayEquals(vtt, reopened.read(resolved, fresh))
        assertEquals(listOf(fresh), reopened.supplement(resolved).subtitles)
        for (file in directory.walkTopDown().filter { it.isFile }) {
            val stored = file.name + file.readBytes().decodeToString()
            assertFalse("Playback credentials leaked", stored.contains("private-"))
            assertFalse("Playback URL leaked", stored.contains("captions.invalid"))
        }
    }

    @Test fun unknownLengthNeedsEofAndCanRecoverAnOmittedTrack() {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        play(cache, declared = -1L, readToEnd = false)
        assertNull(cache.read(episode, track))
        play(cache, declared = -1L)
        val recovered = cache.supplement(episode.copy(subtitles = emptyList()))
        val restored = recovered.subtitles.single()
        assertEquals(track.language, restored.language)
        assertEquals(track.label, restored.label)
        assertTrue(restored.headers.isEmpty())
        assertNull(restored.referer)
        assertArrayEquals(vtt, cache.read(recovered, restored))
    }

    @Test fun playbackToPersistentDownloadUsesNoNetworkAndSurvivesCacheClearing() = kotlinx.coroutines.runBlocking<Unit> {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        val download = temporary.newFolder()
        play(cache)
        val queued = cache.supplement(episode.copy(subtitles = emptyList()))
        val saved = queued.subtitles.single().copy(fileName = "saved.vtt")
        val recovery = OfflineSubtitleRecovery(queued, cache, "Agent", { error("Unexpected refresh") }) { _, _ ->
            error("Unexpected subtitle request")
        }
        val payload = recovery.obtain(saved)
        java.io.File(download, saved.storageName(payload.extension)).writeBytes(payload.bytes)
        cache.clear()
        assertNull(cache.read(queued, saved))
        assertArrayEquals(vtt, saved.savedFile(download)!!.readBytes())
    }

    @Test fun tracksNeverCrossServerEpisodeVariantAudioOrLanguageBoundaries() {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        play(cache)
        assertArrayEquals(vtt, cache.read(episode, track))
        for (other in listOf(
            episode.copy(anilistId = 2), episode.copy(episodeNumber = "3"),
            episode.copy(provider = "server-b"), episode.copy(variant = "hsub"),
            episode.copy(category = "dub"),
        )) {
            assertNull(cache.read(other, track))
            assertTrue(cache.supplement(other.copy(subtitles = emptyList())).subtitles.isEmpty())
        }
        assertNull(cache.read(episode, track.copy(language = "es")))
        assertNull(cache.read(episode, track.copy(label = "English signs")))
    }

    @Test fun earlyEofUnrelatedRequestsAndHtmlDoNotBecomeOfflineCaptions() {
        val cache = PlaybackSubtitleCache(temporary.newFolder())
        play(cache, declared = vtt.size + 100L)
        assertNull(cache.read(episode, track))
        play(cache, uri = "https://captions.invalid/different.vtt")
        assertNull(cache.read(episode, track))
        play(cache, body = "<html><body>Sign in</body></html>".encodeToByteArray())
        assertNull(cache.read(episode, track))
        assertTrue(cache.supplement(episode.copy(subtitles = emptyList())).subtitles.isEmpty())
    }

    @Test fun expiredAndOversizedTracksAreMissesWithoutInterruptingPlayback() {
        var clock = System.currentTimeMillis()
        val cache = PlaybackSubtitleCache(temporary.newFolder(), ttlMs = 60_000L, now = { clock })
        play(cache)
        assertArrayEquals(vtt, cache.read(episode, track))
        clock += 120_000L
        assertNull(cache.read(episode, track))
        assertTrue(cache.supplement(episode.copy(subtitles = emptyList())).subtitles.isEmpty())
        val small = PlaybackSubtitleCache(temporary.newFolder(), maxBytes = 16L)
        play(small)
        assertNull(small.read(episode, track))
    }
}
