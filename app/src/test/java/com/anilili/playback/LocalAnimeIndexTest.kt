package com.anilili.playback

import com.anilili.data.model.Media
import com.anilili.data.model.MediaTitle
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LocalAnimeIndexTest {
    private val bebop = LocalAnimeCandidate(1, "Cowboy Bebop", "cover", episodes = 26)
    private fun video(n: String, audio: String = "sub") =
        LocalVideo("content://test/tree/root/document/$audio$n", "E$n.mkv", 1000, n, audio)
    private fun group(vararg videos: LocalVideo) = LocalAnimeFolder("folder", bebop.title, videos.toList())
    private fun match(
        folder: LocalAnimeFolder, previous: LocalAnimeIndex = LocalAnimeIndex(), partial: Boolean = false,
        search: suspend (String) -> List<LocalAnimeCandidate> = { listOf(bebop) },
    ) = runBlocking {
        matchLocalAnime(LocalFolderScan(listOf(folder), 0, partial), previous,
            lookup = { listOf(bebop.copy(id = 99, title = "Unrelated")) }, search = search, progress = { _, _ -> })
    }

    @Test fun folderPopulatesOfflineLibraryAndPreservesCacheOwnership() {
        val linked = match(group(video("1"), video("1"), video("1", "dub"), video("2"), video("27"))).index
        assertEquals(3, linked.videos.size)
        val files = linked.videos.map { it.asOfflineFile() }
        val offline = offlineEpisodes(emptyList(), files)
        assertEquals(3, offlineSeries(offline).single().playableCount)
        assertEquals("episode:1:sub:1", playableOfflineEpisodeId(1, "sub", "1", emptyList(), files))
        assertEquals("2", offlineSibling(offline.first { it.id == "episode:1:sub:1" }, offline, true)?.metadata?.episodeNumber)
        assertTrue(files.all { it.linked && it.metadata.streamType == "mkv" })
        val owned = files.first().copy(linked = false, uri = "content://owned")
        val merged = mergeOfflineFiles(listOf(owned), files)
        assertEquals(3, merged.size)
        assertEquals(owned, merged.first())
    }

    @Test fun restartAndOfflineRescanKeepExistingLinksAndRespectIndividualRemoval() {
        val initial = match(group(video("1"), video("2"))).index
        val saved = Json.decodeFromString<LocalAnimeIndex>(Json.encodeToString(initial))
        val after = saved.without(setOf(saved.videos.first().id))
        val added = match(group(video("1"), video("2"), video("3")), after) { error("Unexpected network") }
        assertEquals(listOf("2", "3"), added.index.videos.map { it.episode })
        assertEquals(saved.videos.last(), added.index.videos.first())
        assertEquals(2, match(group(video("3")), added.index, partial = true).index.videos.size)
        assertEquals(1, match(group(video("3")), added.index).index.videos.size)
    }

    @Test fun importedTracksSurviveRestartAndFollowRescansWithoutNetwork() {
        val video = video("1")
        val original = match(group(video)).index
        val sub = ExportedSubtitle("content://test/2", "English", "en", "text/vtt")
        val updated = match(group(video.copy(subtitles = listOf(sub))), original) { error("Unexpected search") }.index
        val restored = Json.decodeFromString<LocalAnimeIndex>(Json.encodeToString(updated))
        val offline = restored.videos.single().asOfflineFile()
        assertTrue(offline.linked)
        assertEquals(listOf(sub), offline.subtitles)
        val rescanned = match(group(video), restored).index
        assertTrue(rescanned.videos.single().asOfflineFile().subtitles.isEmpty())
        assertEquals(original.videos.single().addedAt, rescanned.videos.single().addedAt)
    }

    @Test fun sidecarsCannotAttachByPartialEpisodeOrAmbiguousStem() {
        val tracks = LocalAnimeSubtitles(listOf("E1.mkv", "E2.mkv", "E2.mp4"))
        for (name in listOf("E10.en.srt", "E1.5.srt", "E2.fr.srt", "E1.mkv.part", "E1.txt")) {
            tracks.add(name, null) { error("Opened unexpected subtitle") }
        }
        tracks.add("E1.English.1.ttml", null) { "content://test/1" }
        assertEquals("en", tracks.forVideo("E1.mkv").single().language)
        assertEquals("application/ttml+xml", tracks.forVideo("E1.mkv").single().mimeType)
    }

    @Test fun staleHintsAmbiguityAndOutagesCannotSilentlyChooseAnAnime() {
        val folder = group(video("3")).copy(hintedId = 99)
        assertEquals(1, match(folder).index.videos.single().animeId)
        val ambiguous = match(folder) { listOf(bebop, bebop.copy(id = 2)) }
        assertTrue(ambiguous.index.videos.isEmpty())
        assertEquals(2, ambiguous.reviews.single().matches.size)
        val offline = match(folder) { throw IOException() }
        assertEquals(1, offline.unavailable)
        assertTrue(offline.index.videos.isEmpty())
        assertEquals(1, offline.reviews.size)
    }

    @Test fun onlySingleEpisodeTitlesCanInferAnUnnumberedVideo() {
        val folder = group(video("1").copy(episode = null))
        assertTrue(linkedVideos(folder, bebop, 1L).isEmpty())
        assertEquals("1", linkedVideos(folder, bebop.copy(movie = true, episodes = 1), 1L).single().episode)
        assertNull(Media(1, title = MediaTitle(english = "Test"), isAdult = true).localCandidate())
    }

    @Test fun noNetworkStopsRepeatedTimeoutsAndEachPassHasARequestBudget() = runBlocking<Unit> {
        val folders = (1..50).map { group(video("1")).copy(key = "g$it", name = "Anime$it") }
        val listing = LocalFolderScan(folders, 0, false)
        var calls = 0
        val offline = matchLocalAnime(listing, LocalAnimeIndex(), { emptyList() },
            { calls++; throw IOException() }, { _, _ -> })
        assertEquals(2, calls)
        assertEquals(48, offline.deferred)
        calls = 0
        val scan = matchLocalAnime(listing, LocalAnimeIndex(), { emptyList() },
            { calls++; emptyList() }, { _, _ -> })
        assertEquals(25, calls)
        assertEquals(25, scan.deferred)
    }

    @Test(expected = CancellationException::class)
    fun cancellingLookupDoesNotTurnItIntoAnEmptyScan() {
        match(group(video("1"))) { throw CancellationException() }
    }
}
