package com.anilili.data.remote

import com.anilili.data.ProviderCatalog
import com.anilili.data.languageGatedAttemptOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class CommonsFilmProviderTest {
    @Test
    fun `both catalogue paths respect title identity and disabled choices`() {
        val key = CommonsFilmProvider.KEY
        assertTrue(key in ProviderCatalog.selectableProviders(hideAdult = true))
        assertEquals(ProviderCatalog.Source.ANIVEXA, ProviderCatalog.sourceOf(key))
        for (providers in listOf(ProviderCatalog.anivexaProvidersFor(true), ProviderCatalog.fastAnivexaProviders)) {
            assertTrue(key in ProviderCatalog.enabledProviders(providers, emptySet(), 104547))
            assertFalse(key in ProviderCatalog.enabledProviders(providers, setOf(key), 104547))
            // The 1917 film and the 1927 adaptation of Monkey and the Crabs are different releases.
            assertEquals(providers - key, ProviderCatalog.enabledProviders(providers, emptySet(), 10742))
        }
    }

    @Test
    fun `every reviewed film resolves to a distinct direct WebM without credentials`() {
        val ids = listOf(101429, 6654, 7496, 104422, 7497, 104547, 7498, 5873, 5875, 104423)
        val urls = ids.map { id ->
            assertEquals(EpisodeAvailability(setOf(1), emptySet()), CommonsFilmProvider.episodeAvailability(id))
            val request = requireNotNull(NativeProviderParsers.episodeRequest("watch/commons/$id/sub/commons-1"))
            val result = CommonsFilmProvider.sources(request)
            val stream = result.streams.single()
            val uri = URI(stream.url)
            assertEquals("https", uri.scheme)
            assertEquals("upload.wikimedia.org", uri.host)
            assertTrue(uri.path.startsWith("/wikipedia/commons/") && uri.path.endsWith(".webm"))
            assertNull(uri.query)
            assertNull(uri.userInfo)
            assertNull(stream.referer)
            assertTrue(stream.headers.isEmpty())
            assertTrue("Commons requires the legacy-compatible OkHttp transport", stream.avoidCronet)
            assertTrue(stream.isMediaFile && stream.isActive)
            assertTrue(result.subtitles.isEmpty())
            stream.url
        }
        assertEquals(ids.size, urls.toSet().size)
    }

    @Test
    fun `unlisted releases dubs and extra episodes never fall back to another film`() {
        val valid = NativeEpisodeRequest("commons", 6654, "sub", 1)
        for (invalid in listOf(valid.copy(anilistId = 10742), valid.copy(audio = "dub"),
            valid.copy(episode = 2), valid.copy(provider = "other"))) {
            assertThrows(IllegalArgumentException::class.java) { CommonsFilmProvider.sources(invalid) }
        }
    }

    @Test
    fun `original films are manually selectable but never advertised as English subtitles`() {
        val order = listOf("commons", "bee")
        assertEquals(listOf("bee"), languageGatedAttemptOrder(order, "auto", emptyList(), "English"))
        assertEquals(order, languageGatedAttemptOrder(order, "commons", emptyList(), "English"))
    }
}
