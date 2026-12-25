@file:OptIn(com.lagradost.cloudstream3.Prerelease::class, com.lagradost.cloudstream3.InternalAPI::class)

package com.anilili.data.extensions

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** Adapt the predecessor's native search/detail/unit/link conversion to the guarded source contract. */
internal suspend fun cloudStreamCall(api: MainAPI, source: NativeSourceDescription, method: SourceMethod, arguments: JsonArray): JsonElement {
    fun text(index: Int) = arguments[index].extensionString(8192)
    fun options(index: Int) = arguments.getOrNull(index)?.extensionObject() ?: JsonObject(emptyMap())
    fun category(index: Int) = options(index).sourceText("category", 3).orEmpty().ifEmpty { "sub" }.also { require(it in setOf("sub", "dub")) }
    return when (method) {
        SourceMethod.INFO -> buildJsonObject {
            put("name", source.name); put("id", source.sourceId); put("lang", api.lang)
            put("homeSections", JsonArray(cloudStreamHomeSections(api).map { (id, section) -> buildJsonObject {
                put("id", id); put("label", section.name.ifBlank { "Catalogue" })
            } }))
        }
        SourceMethod.SEARCH -> {
            val query = text(0).also { require(it.length <= 512) }; val page = arguments[1].extensionInteger(1, 10000).toInt()
            val result = try { api.search(query, page) }
            catch (unavailable: NotImplementedError) {
                currentCoroutineContext().ensureActive()
                if (page != 1 || !api.hasQuickSearch) throw unavailable
                api.quickSearch(query)?.let { items -> newSearchResponseList(items, false) }
            } ?: error("Native source search did not return a result")
            cataloguePage(result.items, result.hasNext, source)
        }
        SourceMethod.POPULAR, SourceMethod.HOME, SourceMethod.HOME_PAGE -> {
            check(api.hasMainPage) { "Native source has no home catalogue" }
            val opts = options(0); val page = opts["page"]?.extensionInteger(1, 10000)?.toInt() ?: 1
            val sections = cloudStreamHomeSections(api)
            val selected = opts.sourceText("section", 64)
            val section = if (selected == null) sections.firstOrNull()?.second else sections.singleOrNull { it.first == selected }?.second
            checkNotNull(section) { "Native source catalogue selection changed" }
            val response = api.getMainPage(page, MainPageRequest(section.name, section.data, section.horizontalImages))
                ?: error("Native source home did not return a result")
            val items = response.items.flatMap { it.list }; cataloguePage(items, response.hasNext, source)
        }
        SourceMethod.DETAIL, SourceMethod.EPISODES -> {
            val locator = CloudStreamLocator.title(text(0))
            val response = api.load(locator.request) ?: error("Native title is unavailable")
            val episodes = cloudStreamEpisodes(response, category(1))
            if (method == SourceMethod.EPISODES) episodes else buildJsonObject {
                put("id", locator.id); put("url", CloudStreamLocator.encodeTitle(locator.id, response.url)); put("title", response.name)
                classification(response.type, source)
                response.posterUrl?.let { put("cover", it) }; response.posterHeaders?.let { put("coverHeaders", headers(it)) }
                response.backgroundPosterUrl?.let { put("banner", it); response.posterHeaders?.let { values -> put("bannerHeaders", headers(values)) } }
                response.plot?.let { put("description", it) }; response.tags?.let { put("genres", JsonArray(it.map(::JsonPrimitive))) }
                response.contentRating?.takeIf { it.length <= 256 }?.let { put("contentRating", it) }
                response.score?.let { put("score", it.toDouble(100)) }
                if (response is AnimeLoadResponse) {
                    response.engName?.let { put("englishTitle", it) }
                    put("subCount", response.episodes[DubStatus.Subbed].orEmpty().size); put("dubCount", response.episodes[DubStatus.Dubbed].orEmpty().size)
                }
                put("cast", JsonArray(response.actors.orEmpty().take(128).map { member -> buildJsonObject {
                    put("name", member.actor.name); member.actor.image?.let { put("image", it) }
                    (member.roleString ?: member.role?.name)?.let { put("role", it) }
                    member.voiceActor?.let { voice -> put("voiceActor", voice.name); voice.image?.let { put("voiceImage", it) } }
                } }))
                val related = response.recommendations.orEmpty()
                val owned = related.take(300).filter { row ->
                    row.apiName == api.name && (row.type?.let(::cloudStreamKind) ?: source.contentKinds.singleOrNull()) in source.contentKinds
                }
                put("recommendations", cataloguePage(owned, false, source).getValue("items"))
                put("omittedRecommendations", related.size - owned.size)
                put("episodes", episodes)
            }
        }
        SourceMethod.STREAMS -> {
            val data = CloudStreamLocator.unit(text(0)); val audio = category(1)
            val operation = currentCoroutineContext()
            val lock = Any(); val links = mutableListOf<ExtractorLink>(); val subtitles = mutableListOf<SubtitleFile>()
            val ok = api.loadLinks(data, false, { subtitle -> synchronized(lock) {
                operation.ensureActive(); require(subtitles.size < 256); subtitles += subtitle
            } }, { link -> synchronized(lock) {
                operation.ensureActive(); require(links.size < 500); links += link
            } })
            operation.ensureActive()
            synchronized(lock) {
                check(ok || links.isNotEmpty()) { "Native source could not resolve playback" }
                require(subtitles.all { it.headers.isNullOrEmpty() } && links.size.toLong() * subtitles.size <= 2000) { "Native subtitles require typed transport" }
                JsonArray(links.map { link ->
                    // Rich native links require the typed native transport; JSON cannot mint its privileges.
                    require(link !is DrmExtractorLink && link !is ExtractorLinkPlayList && link.audioTracks.isEmpty()
                        && link.type in setOf(ExtractorLinkType.M3U8, ExtractorLinkType.DASH, ExtractorLinkType.VIDEO)) { "Native stream requires typed transport" }
                    buildJsonObject {
                        put("url", link.url); put("label", link.name); put("kind", audio)
                        if (link.quality > 0 && link.quality != 400) put("quality", "${link.quality}p")
                        put("container", when (link.type) { ExtractorLinkType.M3U8 -> "hls"; ExtractorLinkType.DASH -> "dash"; else -> "mp4" })
                        put("headers", headers(link.getAllHeaders()))
                        put("subtitles", JsonArray(subtitles.map { buildJsonObject { put("url", it.url); put("lang", it.lang) } }))
                    }
                })
            }
        }
        else -> throw SourceMethodUnavailable(method)
    }
}

/** Do not send configured request URLs/data to the UI or accept arbitrary request data back. */
private fun cloudStreamHomeSections(api: MainAPI): List<Pair<String, MainPageData>> {
    if (!api.hasMainPage) return emptyList()
    val sections = api.mainPage.toList()
    require(sections.size <= 128) { "Native home section limit" }
    return sections.mapIndexed { index, section ->
        require(section.name.length <= 160 && section.name.none { it < ' ' } && section.data.length <= 8192)
        val id = extensionSha256(extensionCanonical(buildJsonArray {
            add(index); add(section.name); add(section.data); add(section.horizontalImages)
        }))
        id to section
    }
}

private fun cataloguePage(items: List<SearchResponse>, more: Boolean, source: NativeSourceDescription): JsonObject {
    require(items.size <= 300)
    val videos = if (source.packageKey == archiveVideoPackageKey && source.nativeVersion == 1)
        items.filterNot { it.type == TvType.Audio }
    else items
    return buildJsonObject {
        put("hasMore", more); put("items", JsonArray(videos.map { row -> buildJsonObject {
            put("id", extensionSha256(row.url.toByteArray(Charsets.UTF_8)))
            put("url", CloudStreamLocator.encodeTitle(extensionSha256(row.url.toByteArray(Charsets.UTF_8)), row.url)); put("title", row.name)
            classification(row.type, source)
            row.posterUrl?.let { put("cover", it) }; row.posterHeaders?.let { put("coverHeaders", headers(it)) }
            row.score?.let { put("score", it.toDouble(100)) }
            row.quality?.let { put("quality", it.name) }
            (row as? AnimeSearchResponse)?.let { anime ->
                if (anime.dubStatus?.contains(DubStatus.Dubbed) == true) put("dubBadge", "DUB")
                anime.episodes[DubStatus.Subbed]?.takeIf { it >= 0 }?.let { put("subCount", it) }
                anime.episodes[DubStatus.Dubbed]?.takeIf { it >= 0 }?.let { put("dubCount", it) }
            }
        } }))
    }
}
private fun JsonObjectBuilder.classification(type: TvType?, source: NativeSourceDescription) {
    val kind = type?.let(::cloudStreamKind) ?: source.contentKinds.singleOrNull() ?: error("Ambiguous native title kind")
    put("type", kind.name.lowercase())
    if (type == TvType.AnimeMovie || type == TvType.Movie) put("format", "MOVIE")
    if (type == TvType.OVA) put("format", "OVA")
    if (type == TvType.NSFW) put("isAdult", true)
}
private fun headers(values: Map<String, String>) = JsonObject(values.mapValues { JsonPrimitive(it.value) })

private fun cloudStreamEpisodes(response: LoadResponse, category: String): JsonArray {
    val episodes = when (response) {
        is AnimeLoadResponse -> response.episodes[if (category == "dub") DubStatus.Dubbed else DubStatus.Subbed].orEmpty()
        is TvSeriesLoadResponse -> response.episodes
        is MovieLoadResponse -> return JsonArray(listOf(buildJsonObject {
            put("id", "movie"); put("url", CloudStreamLocator.encodeUnit(response.dataUrl)); put("number", 1); put("title", response.name)
            if (response.comingSoon || response.dataUrl.isBlank()) put("unavailable", "Not yet available")
        }))
        is LiveStreamLoadResponse -> return JsonArray(listOf(buildJsonObject {
            put("id", "live"); put("url", CloudStreamLocator.encodeUnit(response.dataUrl)); put("title", response.name)
            if (response.comingSoon || response.dataUrl.isBlank()) put("unavailable", "Not yet available")
        }))
        else -> error("Native title requires an additional typed unit converter")
    }
    require(episodes.size <= 20000)
    return JsonArray(episodes.map { episode -> buildJsonObject {
        put("id", extensionSha256(episode.data.toByteArray(Charsets.UTF_8)))
        put("url", CloudStreamLocator.encodeUnit(episode.data, category.takeIf { response is AnimeLoadResponse }))
        put("title", episode.name ?: episode.episode?.let { "Episode $it" } ?: "Episode")
        episode.episode?.let { put("number", it) }; episode.season?.takeIf { it >= 0 }?.let { put("season", it) }
        episode.posterUrl?.let { put("thumbnail", it) }; episode.description?.let { put("description", it) }
        episode.date?.let { put("date", it.toString()) }
    } })
}

/** Ephemeral locators retain a catalogue identity across load redirects; never exported as progress. */
internal object CloudStreamLocator {
    internal class Title(val id: String, val request: String)
    fun encodeTitle(id: String, request: String): String = encode(buildJsonObject { put("kind", "title"); put("id", id); put("request", request) })
    fun encodeUnit(data: String, audio: String? = null): String = encode(buildJsonObject {
        require(audio == null || audio in setOf("sub", "dub"))
        put("kind", "unit"); put("data", data); audio?.let { put("audio", it) }
    })
    fun title(value: String): Title {
        val root = decode(value); root.fields("kind", "id", "request"); require(root["kind"] == JsonPrimitive("title"))
        return Title(root.getValue("id").extensionString(64, EXTENSION_HASH), root.getValue("request").extensionString(8192))
    }
    fun unit(value: String): String {
        val root = unitValue(value)
        return root.getValue("data").extensionString(8192)
    }
    fun unitAudio(value: String): String? = unitValue(value).sourceText("audio", 3)
    private fun unitValue(value: String): JsonObject {
        val root = decode(value)
        if ("audio" in root) {
            root.fields("kind", "data", "audio"); require(root.getValue("audio").extensionString(3) in setOf("sub", "dub"))
        } else root.fields("kind", "data")
        require(root["kind"] == JsonPrimitive("unit"))
        return root
    }
    private fun encode(value: JsonObject) = value.toString().also { require(it.length <= 8192) }
    private fun decode(value: String) = extensionJson(value.toByteArray(Charsets.UTF_8), 32 * 1024)
}
