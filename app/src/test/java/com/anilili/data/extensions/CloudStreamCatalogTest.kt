@file:OptIn(com.lagradost.cloudstream3.Prerelease::class, com.lagradost.cloudstream3.InternalAPI::class)

package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.model.MediaKind
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CloudStreamCatalogTest {
    private val source = NativeSourceDescription("a".repeat(64), null, NativeCloudStreamSelector("fixture.Provider", "Fixture", "b".repeat(64)),
        7, setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV), listOf("en"), setOf("search", "detail", "episodes", "streams"), "general")
    private val origin = SourceCatalogOrigin("https://repository.example/repo.json", source, "viewer", "c".repeat(64))
    private val titleId = "d".repeat(64)
    private fun locator(url: String = "https://source.example/title") = CloudStreamLocator.encodeTitle(titleId, url)
    private fun detailArguments(locator: String = locator(), category: String = "sub") = buildJsonArray {
        add(locator); add(buildJsonObject { put("category", category) })
    }

    @Test fun homeMetadataIsBoundedAndNeverExposesRequestDataOrAcceptsAReplacedSelector() = runBlocking<Unit> {
        var declared = listOf(MainPageData("Featured", "private-home-token", true))
        var requests = 0
        val api = object : MainAPI() {
            override val hasMainPage = true
            override val mainPage get() = declared
            override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
                requests++
                assertEquals("private-home-token", request.data); assertTrue(request.horizontalImages)
                return newHomePageResponse(request, emptyList(), false)
            }
        }
        val info = cloudStreamCall(api, source, SourceMethod.INFO, JsonArray(emptyList()))
        assertFalse(info.toString().contains("private-home-token"))
        val selector = info.jsonObject.getValue("homeSections").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
        val arguments = buildJsonArray { add(buildJsonObject { put("section", selector); put("page", 3) }) }
        cloudStreamCall(api, source, SourceMethod.POPULAR, arguments); assertEquals(1, requests)
        declared = listOf(MainPageData("Featured", "changed-private-token", true))
        assertTrue(runCatching { cloudStreamCall(api, source, SourceMethod.POPULAR, arguments) }.isFailure)
        assertEquals(1, requests)
        declared = List(129) { MainPageData("Section $it", "request-$it") }
        assertTrue(runCatching { cloudStreamCall(api, source, SourceMethod.INFO, JsonArray(emptyList())) }.isFailure)
    }

    @Test fun progressiveSdkSnapshotsAreEarlyBoundedAndFrozenAfterCancellation() = runBlocking<Unit> {
        var late: ((ExtractorLink) -> Unit)? = null
        var drained = false
        val proceed = CompletableDeferred<Unit>()
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                late = callback
                callback(newExtractorLink("fixture", "First", "https://video.example/720.mp4", ExtractorLinkType.VIDEO) { quality = 720 })
                try { proceed.await() } finally { drained = true }
                subtitleCallback(newSubtitleFile("English", "https://captions.example/en.vtt") { headers = mapOf("Cookie" to "private-caption") })
                callback(newExtractorLink("fixture", "Late", "https://video.example/1080.mp4", ExtractorLinkType.VIDEO) { quality = 1080 })
                awaitCancellation()
            }
        }
        val snapshots = Channel<List<SourceVideoSource>>(Channel.UNLIMITED)
        val work = launch { cloudStreamVideos(api, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }).collect { snapshots.send(it) } }
        try {
            val first = withTimeout(5000) { snapshots.receive() }
            assertEquals("720p", first.single().quality)
            assertFalse(drained)
            proceed.complete(Unit)
            val last = withTimeout(5000) {
                var next = snapshots.receive()
                while (next.size != 2) next = snapshots.receive()
                next
            }
            assertEquals(listOf("720p", "1080p"), last.map { it.quality })
            assertEquals("private-caption", last[0].subtitles.single().headers["Cookie"])
        } finally { work.cancelAndJoin() }
        assertTrue(runCatching { late!!.invoke(newExtractorLink("late", "Late", "https://video.example/late.mp4", ExtractorLinkType.VIDEO)) }.isFailure)
    }

    @Test fun archiveMoviesRequireTheExplicitPackageAndIgnoreAudioResults() = runBlocking<Unit> {
        val repo = videoRepositoryDirectory.single { it.url == CLOUDSTREAM_REPOSITORY }.url
        val hash = "54f3de560bebeff2e4a10d1163f6146313c59061d21c3a230125611f01b531eb"
        val api = object : MainAPI() {
            override var mainUrl = "https://archive.org"
            override var name = "Internet Archive"
            override val supportedTypes = setOf(TvType.Others)
            override suspend fun search(query: String, page: Int): SearchResponseList = newSearchResponseList(listOf(
                newMovieSearchResponse("Recording", "$mainUrl/details/audio", TvType.Audio),
                newMovieSearchResponse("Film", "$mainUrl/details/film", TvType.Movie),
            ), true)
            override suspend fun load(url: String) = newMovieLoadResponse("Film", url, TvType.Movie, "film")
        }
        fun registration(url: String = repo, id: String = "InternetArchiveProvider", explicit: Boolean = true,
            digest: String = hash, version: Int = 1): NativeSourceDescription {
            val code = NativePackageCode(url, id, explicit, NativeExtensionArtifact(28037, digest),
                "recloudstream.InternetArchivePlugin", version, false)
            return describeCloudStreamSources(code, listOf(api), false, emptyMap()).single()
        }
        val source = registration()
        assertEquals(setOf(MediaKind.MOVIE, MediaKind.TV), source.contentKinds)
        for (other in listOf(registration(url = "https://other.example/repo.json"), registration(id = "Copy"),
            registration(explicit = false), registration(digest = "0".repeat(64)), registration(version = 2))) {
            assertEquals(setOf(MediaKind.TV), other.contentKinds)
        }
        val origin = SourceCatalogOrigin(repo, source)
        val page = decodeSourceMediaPage(origin, cloudStreamCall(api, source, SourceMethod.SEARCH,
            buildJsonArray { add("film"); add(1) }))
        assertEquals(true, page.hasMore)
        val film = page.items.single()
        assertEquals(MediaKind.MOVIE, film.ref.kind)
        val detail = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL,
            detailArguments(film.locator)), film.ref)
        assertEquals(film.ref.target, detail.item.ref.target)
        assertEquals("film", CloudStreamLocator.unit(requireNotNull(detail.units).single().locator))
    }

    @Test fun paginatedNativeSearchRetainsPagingAndAnimeFilmClassification() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun search(query: String, page: Int): SearchResponseList {
                assertEquals("film", query); assertEquals(3, page)
                return newSearchResponseList(listOf(newMovieSearchResponse("Anime film", "https://source.example/film", TvType.AnimeMovie)), true)
            }
            override suspend fun search(query: String): List<SearchResponse>? = error("Wrong overload")
        }
        val value = cloudStreamCall(api, source, SourceMethod.SEARCH, buildJsonArray { add("film"); add(3) })
        val page = decodeSourceMediaPage(origin, value)
        assertEquals(true, page.hasMore); assertEquals(MediaKind.ANIME, page.items.single().ref.kind)
        assertEquals("MOVIE", page.items.single().ref.format)
        assertEquals("https://source.example/film", CloudStreamLocator.title(page.items.single().locator).request)
    }

    @Test fun legacyAndQuickSearchFallbackDoNotHideProviderFailuresOrInventLaterPages() = runBlocking<Unit> {
        val legacy = object : MainAPI() {
            override suspend fun search(query: String) = listOf(newMovieSearchResponse("Legacy", "https://source.example/legacy"))
        }
        val args = buildJsonArray { add("query"); add(1) }
        assertEquals(false, decodeSourceMediaPage(origin, cloudStreamCall(legacy, source, SourceMethod.SEARCH, args)).hasMore)
        var quickCalls = 0
        val quick = object : MainAPI() {
            override val hasQuickSearch = true
            override suspend fun quickSearch(query: String): List<SearchResponse> { quickCalls++; return emptyList() }
        }
        assertTrue(decodeSourceMediaPage(origin, cloudStreamCall(quick, source, SourceMethod.SEARCH, args)).items.isEmpty())
        assertEquals(1, quickCalls)
        assertTrue(runCatching { cloudStreamCall(quick, source, SourceMethod.SEARCH, buildJsonArray { add("query"); add(2) }) }.isFailure)
        val failed = object : MainAPI() {
            override val hasQuickSearch = true
            override suspend fun search(query: String, page: Int): SearchResponseList = error("Fixture provider failure")
            override suspend fun quickSearch(query: String): List<SearchResponse> = error("Failure was hidden")
        }
        val failure = runCatching { cloudStreamCall(failed, source, SourceMethod.SEARCH, args) }.exceptionOrNull()
        assertEquals("Fixture provider failure", failure?.message)
    }

    @Test fun detailRedirectAndRepeatedLoadKeepExactOriginalTitleIdentity() = runBlocking<Unit> {
        val requests = mutableListOf<String>()
        val api = object : MainAPI() {
            override suspend fun load(url: String): LoadResponse {
                requests += url
                return newMovieLoadResponse("Film", "https://source.example/moved", TvType.AnimeMovie, "opaque-native-data")
            }
        }
        val expected = origin.ref(titleId, MediaKind.ANIME, "MOVIE")
        val first = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments()), expected)
        val second = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments(first.item.locator)), expected)
        assertEquals(expected.target, second.item.ref.target)
        assertEquals(listOf("https://source.example/title", "https://source.example/moved"), requests)
        assertEquals("opaque-native-data", CloudStreamLocator.unit(requireNotNull(second.units).single().locator))
    }

    @Test fun detailRetainsCastAndVoiceWithoutAdoptingForeignRecommendationsOrTrackerClaims() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override var name = "Fixture"
            override suspend fun load(url: String): LoadResponse = newMovieLoadResponse("Film", url, TvType.AnimeMovie, "video-data") {
                contentRating = "TV-14"
                actors = listOf(ActorData(Actor("Character", "https://images.example/character.png"), ActorRole.Main,
                    "Lead role", Actor("Voice actor", "https://images.example/voice.png")))
                val foreign = object : MainAPI() { override var name = "Another provider" }
                recommendations = listOf(newMovieSearchResponse("Related anime film", "https://source.example/related", TvType.AnimeMovie),
                    foreign.newMovieSearchResponse("Foreign source", "https://foreign.example/title", TvType.AnimeMovie),
                    newMovieSearchResponse("Unclassified", "https://source.example/unknown", TvType.AnimeMovie).apply { type = null })
                // Raw SDK tracker claims have no reviewed Anilife mapping in this RC scope.
                syncData["unreviewed-tracker-claim"] = "123"
            }
        }
        val detail = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments()))
        assertEquals(titleId, CloudStreamLocator.title(detail.item.locator).id)
        val cast = detail.cast.single()
        assertEquals("Character", cast.name); assertEquals("Lead role", cast.role); assertEquals("Voice actor", cast.voiceActor)
        assertEquals("https://images.example/character.png", cast.image!!.url)
        assertEquals("https://images.example/voice.png", cast.voiceImage!!.url)
        val related = detail.recommendations.single()
        assertEquals("Related anime film", related.title); assertEquals(MediaKind.ANIME, related.ref.kind); assertEquals("MOVIE", related.ref.format)
        assertEquals("https://source.example/related", CloudStreamLocator.title(related.locator).request)
        assertEquals(detail.item.ref.sourceRef!!.providerId, related.ref.sourceRef!!.providerId)
        assertEquals(2L, detail.omittedRecommendations)
        assertTrue(detail.item.claimedAliases.isEmpty()); assertTrue(detail.item.ref.aliases.isEmpty())
        assertEquals("video-data", CloudStreamLocator.unit(detail.units!!.single().locator))
        assertEquals("TV-14", detail.contentClassification!!.label)
        assertEquals("Fixture", detail.contentClassification.source)
        assertEquals("source-reported", detail.contentClassification.scheme)
        assertNull(detail.contentClassification.region)
    }

    @Test fun animeSubDubSelectionAndSeasonOrderingPreserveEveryRequestedUnit() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun load(url: String): LoadResponse = newAnimeLoadResponse("Series", url, TvType.Anime) {
                episodes = mutableMapOf(
                    DubStatus.Subbed to listOf(newEpisode("sub-s2", { season = 2; episode = 1 }, false), newEpisode("special", { season = 0; episode = 1 }, false)),
                    DubStatus.Dubbed to listOf(newEpisode("dub-s1", { season = 1; episode = 1 }, false)))
            }
        }
        val sub = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments()))
        val dub = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments(category = "dub")))
        assertEquals(2L, sub.item.subCount); assertEquals(1L, sub.item.dubCount)
        assertEquals(setOf("special", "sub-s2"), sub.units!!.map { CloudStreamLocator.unit(it.locator) }.toSet())
        assertEquals("dub-s1", CloudStreamLocator.unit(dub.units!!.single().locator))
        assertEquals(setOf(0L, 2L), sub.units.map { it.season }.toSet())
    }

    @Test fun dubOnlyTitleRetainsIdentityAndResolvesOnlyItsExplicitlyChosenEpisodeAudio() = runBlocking<Unit> {
        var resolutions = 0
        val api = object : MainAPI() {
            override suspend fun load(url: String): LoadResponse = newAnimeLoadResponse("Dub only", url, TvType.Anime) {
                episodes = mutableMapOf(DubStatus.Dubbed to listOf(newEpisode("dub-only-data", { episode = 1 }, false)))
            }
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit,
                callback: (ExtractorLink) -> Unit): Boolean {
                assertEquals("dub-only-data", data); resolutions++
                callback(newExtractorLink("fixture", "1080", "https://video.example/dub.mp4", ExtractorLinkType.VIDEO) { quality = 1080 })
                return true
            }
        }
        val sub = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments()))
        assertEquals(0L, sub.item.subCount); assertEquals(1L, sub.item.dubCount); assertTrue(sub.units!!.isEmpty())
        val dub = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments(category = "dub")), sub.item.ref)
        assertEquals(sub.item.ref.target, dub.item.ref.target)
        val unit = dub.units!!.single()
        fun arguments(category: String) = buildJsonArray { add(unit.locator); add(buildJsonObject { put("category", category) }) }
        val resolved = cloudStreamVideos(api, arguments("dub")).toList().last().single()
        assertEquals(SourceVideoAudio.DUB, resolved.audio); assertEquals("1080p", resolved.quality)
        assertTrue(runCatching { cloudStreamVideos(api, arguments("sub")).toList() }.isFailure)
        assertEquals(1, resolutions)
        val refreshed = decodeSourceMediaDetail(origin, cloudStreamCall(api, source, SourceMethod.DETAIL, detailArguments(category = "dub")))
        assertEquals(unit.ref, refreshed.units!!.single().ref)
    }

    @Test fun ordinaryNativeLinksPreserveExplicitQualityHeadersAndAllSubtitles() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                assertEquals("opaque", data)
                subtitleCallback(SubtitleFile("English", "https://subtitle.example/en.vtt"))
                callback(newExtractorLink("fixture", "1080 mirror", "https://video.example/master.m3u8", ExtractorLinkType.M3U8) {
                    quality = 1080; referer = "https://source.example/"; headers = mapOf("User-Agent" to "fixture")
                })
                callback(newExtractorLink("fixture", "Auto", "https://video.example/auto.m3u8", ExtractorLinkType.M3U8) { quality = 400 })
                return true
            }
        }
        val result = decodeSourceVideoSources(cloudStreamCall(api, source, SourceMethod.STREAMS,
            buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")); add(buildJsonObject { put("category", "dub") }) }))
        assertEquals(listOf("1080p", null), result.map { it.quality }); assertEquals(SourceVideoAudio.DUB, result.first().audio)
        assertEquals("https://source.example/", result.first().headers["Referer"])
        assertTrue(result.all { it.subtitles.single().language == "English" })
    }

    @Test fun nativeDashRetainsItsContainerAndCancellationPropagates() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(newExtractorLink("fixture", "DASH", "https://video.example/manifest.mpd", ExtractorLinkType.DASH)); return true
            }
        }
        val args = buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }
        assertEquals(SourceVideoContainer.DASH, decodeSourceVideoSources(cloudStreamCall(api, source, SourceMethod.STREAMS, args)).single().container)
        val entered = CompletableDeferred<Unit>()
        val pending = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                entered.complete(Unit); awaitCancellation()
            }
        }
        val task = async { cloudStreamCall(pending, source, SourceMethod.STREAMS, args) }
        entered.await(); task.cancelAndJoin(); assertTrue(task.isCancelled)
        assertTrue(runCatching { CloudStreamLocator.encodeUnit("x".repeat(8192)) }.isFailure)
        assertTrue(runCatching { CloudStreamLocator.unit(locator()) }.isFailure)
    }

    @Test fun sdkDrmCannotBecomeAnUnprivilegedJsonVideoByLosingItsKeys() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(newDrmExtractorLink("fixture", "Protected", "https://video.example/manifest.mpd", ExtractorLinkType.DASH,
                    androidx.media3.common.C.CLEARKEY_UUID) { kid = "a".repeat(32); key = "b".repeat(32) })
                return true
            }
        }
        val failure = runCatching { cloudStreamCall(api, source, SourceMethod.STREAMS, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }) }.exceptionOrNull()
        assertEquals("Native stream requires typed transport", failure?.message)
        assertFalse(failure.toString().contains("a".repeat(32)))
    }

    @Test fun typedVideoSnapshotsSubtitleHeadersAndUsesResolvedUnitAudioOnly() = runBlocking<Unit> {
        var late: ((SubtitleFile) -> Unit)? = null
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                assertEquals("opaque", data); late = subtitleCallback
                val subtitle = newSubtitleFile("English", "https://subtitle.example/en.vtt") { headers = mapOf("Cookie" to "subtitle-private-fixture") }
                subtitleCallback(subtitle); subtitle.headers = mapOf("Cookie" to "changed"); subtitle.url = "https://changed.example/caption"
                val link = newExtractorLink("fixture", "Mirror", "https://video.example/master.m3u8", ExtractorLinkType.M3U8) { quality = 1080 }
                callback(link); link.headers = mapOf("Cookie" to "late-change"); link.quality = 720
                return true
            }
        }
        val arguments = buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque", "dub")); add(buildJsonObject { put("category", "dub") }) }
        val video = cloudStreamVideo(api, arguments).single()
        assertEquals(SourceVideoAudio.DUB, video.audio); assertEquals("1080p", video.quality); assertNull(video.headers["Cookie"])
        assertEquals("https://subtitle.example/en.vtt", video.subtitles.single().url)
        assertEquals("subtitle-private-fixture", video.subtitles.single().headers["Cookie"])
        assertTrue(runCatching { late!!.invoke(newSubtitleFile("late", "https://subtitle.example/late")) }.isFailure)
        val unknown = cloudStreamVideo(api, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")); add(buildJsonObject { put("category", "dub") }) }).single()
        assertEquals(SourceVideoAudio.UNKNOWN, unknown.audio)
        assertTrue(runCatching { cloudStreamVideo(api, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque", "sub")); add(buildJsonObject { put("category", "dub") }) }) }.isFailure)
    }

    @Test fun typedVideoRejectsUnsafeSubtitleHeadersAndRichLinkDowngrade() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                subtitleCallback(newSubtitleFile("English", "https://subtitle.example/en.vtt") { headers = mapOf("Host" to "private.example") })
                return true
            }
        }
        val args = buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }
        assertTrue(runCatching { cloudStreamVideo(api, args) }.isFailure)
        val drm = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(newDrmExtractorLink("fixture", "Protected", "https://video.example/manifest.mpd", ExtractorLinkType.DASH,
                    androidx.media3.common.C.CLEARKEY_UUID) { kid = "a".repeat(32); key = "b".repeat(32); licenseUrl = "https://license.example/private" })
                return true
            }
        }
        val failure = runCatching { cloudStreamVideo(drm, args) }.exceptionOrNull()
        assertEquals("Native DRM specifies conflicting inline and license delivery", failure?.message)
        assertFalse(failure.toString().contains("b".repeat(32)))
    }

    @Test fun typedInlineClearKeyNeverEntersTheOrdinaryJsonVideoContract() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(newDrmExtractorLink("fixture", "Protected", "https://video.example/manifest.mpd", ExtractorLinkType.DASH,
                    androidx.media3.common.C.CLEARKEY_UUID) { kid = "a".repeat(32); key = "b".repeat(32) })
                return true
            }
        }
        val args = buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }
        val typed = cloudStreamVideo(api, args).single()
        assertNotNull(typed.drm); assertEquals(SourceVideoContainer.DASH, typed.container)
        assertEquals("SourceInlineClearKey", typed.drm.toString())
        assertTrue(runCatching { cloudStreamCall(api, source, SourceMethod.STREAMS, args) }.isFailure)
        val ordinary = decodeSourceVideoSources(buildJsonArray { add(buildJsonObject {
            put("url", "https://video.example/manifest.mpd"); put("container", "dash")
            put("drm", buildJsonObject { put("kid", "a".repeat(32)); put("key", "b".repeat(32)) })
        }) }).single()
        assertNull(ordinary.drm)
    }

    @Test fun typedLicenseMetadataRetainsExactEndpointSchemeHeadersAndParametersWithoutJsonDelivery() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(newDrmExtractorLink("fixture", "Protected", "https://video.example/manifest.mpd", ExtractorLinkType.DASH,
                    androidx.media3.common.C.WIDEVINE_UUID) {
                    licenseUrl = "https://license.example/request?token=private-fixture"
                    headers = mapOf("Authorization" to "private-fixture")
                    keyRequestParameters = hashMapOf("customData" to "private-parameter")
                })
                return true
            }
        }
        val result = cloudStreamVideo(api, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }).single()
        val drm = result.drm as SourceLicenseDrm
        assertEquals("license.example", drm.url.host); assertEquals("private-fixture", drm.headers["Authorization"])
        assertEquals("private-parameter", drm.parameters["customData"]); assertEquals("SourceLicenseDrm", drm.toString())
    }

    @Test fun typedPlaylistAndExternalAudioPreserveOrderDurationAndPerTrackHeaders() = runBlocking<Unit> {
        val api = object : MainAPI() {
            override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                callback(ExtractorLinkPlayList("fixture", "Split", listOf(PlayListItem("https://video.example/one.mp4", 2_000_000),
                    PlayListItem("https://other.example/two.mp4", 3_000_000)), "https://source.example/", 1080,
                    mapOf("Authorization" to "parts-private-fixture"), type = ExtractorLinkType.VIDEO,
                    audioTracks = listOf(newAudioFile("https://audio.example/track.m4a") { headers = mapOf("Cookie" to "audio-private-fixture") })))
                return true
            }
        }
        val result = cloudStreamVideo(api, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }).single()
        assertEquals("https://video.example/one.mp4", result.url)
        assertEquals(listOf(2_000_000L, 3_000_000L), result.parts.map { it.durationUs })
        assertEquals("https://other.example/two.mp4", result.parts[1].url)
        assertEquals("parts-private-fixture", result.parts[1].headers["Authorization"])
        assertEquals("audio-private-fixture", result.audioTracks.single().headers["Cookie"])
        assertTrue(runCatching { cloudStreamCall(api, source, SourceMethod.STREAMS, buildJsonArray { add(CloudStreamLocator.encodeUnit("opaque")) }) }.isFailure)
    }
}
