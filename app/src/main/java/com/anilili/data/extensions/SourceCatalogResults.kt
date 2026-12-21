package com.anilili.data.extensions

import com.anilili.data.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Source-owned locators and headers are ephemeral, never portable library or route payloads. */
internal class SourceMediaItem(val profileId: String, val configurationSha256: String?, val ref: MediaRef, val locator: String, val title: String, val englishTitle: String?,
    val cover: SourcePageImage?, val banner: SourcePageImage?, val genres: List<String>, val status: String?,
    val isAdult: Boolean?, val score: Double?, val quality: String?, val dubBadge: String?,
    val subCount: Long?, val dubCount: Long?, val claimedAliases: List<MediaAlias>,
    val authority: SourceResourceAuthority? = null) {
    override fun toString(): String = "SourceMediaItem"
}

internal class SourceMediaPage(val items: List<SourceMediaItem>, val hasMore: Boolean?,
    val continuation: SourceCatalogContinuation? = null)
internal class SourceCastMember(val name: String, val role: String?, val image: SourcePageImage?,
    val voiceActor: String?, val voiceImage: SourcePageImage?) {
    override fun toString(): String = "SourceCastMember"
}
internal class SourceMediaDetail(val item: SourceMediaItem, val description: String?, val author: String?, val artist: String?,
    val units: List<SourceMediaUnit>?, val cast: List<SourceCastMember> = emptyList(),
    val recommendations: List<SourceMediaItem> = emptyList(), val omittedRecommendations: Long = 0,
    val contentClassification: ContentClassification? = null) {
    override fun toString(): String = "SourceMediaDetail"
}
internal class SourceMediaUnit(val profileId: String, val configurationSha256: String?, val media: MediaRef, val unitId: String, val locator: String, val title: String,
    val ordinal: String?, val season: Long?, val scanlator: String?, val date: String?, val thumbnail: SourcePageImage?,
    val description: String?, val filler: Boolean?, val unavailable: String?, val authority: SourceResourceAuthority? = null) {
    val ref = MediaUnitRef(media.target, unitId)
    val scanlatorLabel: String? get() = scanlator?.filterNot { it in '\u200b'..'\u200f' || it == '\ufeff' }
    override fun toString(): String = "SourceMediaUnit"
}

internal class SourceCatalogOrigin(val baseUrl: String, val source: SourceDescriptor, val profileId: String = "default", val configurationSha256: String? = null,
    val resourceAuthority: SourceResourceAuthority? = null) {
    init {
        require(EXTENSION_ID.matches(source.sourceId) && source.identity == "${source.engine}:${source.sourceId}")
        if (source.engine == "quickjs") require(normalizeExtensionRepositoryUrl(baseUrl) == baseUrl)
        else {
            require(source.engine in setOf("cloudstream", "aniyomi", "mihon", "stremio", "lnreader", "mangayomi", "kotatsu"))
            val address = baseUrl.toHttpUrl()
            require(baseUrl.length <= 512 && baseUrl == address.toString() && address.query == null
                && baseUrl.none { it <= ' ' || it == '\\' || it == '\u007f' }) { "Invalid source repository identity" }
            requireSourceUrl(address)
        }
    }
    private val repository = "origin-" + extensionSha256(baseUrl.toByteArray(Charsets.UTF_8))
    private val evidence = IdentityProvenance(if (source.engine == "quickjs") "signed-extension-package" else "extension-source-contract")
    fun ref(id: String, kind: MediaKind, format: String?): MediaRef {
        require(kind in source.contentKinds)
        val bound = MediaSourceRef(source.engine, repository, source.sourceId, extensionSha256(id.toByteArray(Charsets.UTF_8)), evidence)
        return MediaRef(kind, bound.mediaKey(kind), emptyList(), format, bound)
    }
    fun requireOwned(ref: MediaRef) {
        val bound = requireNotNull(ref.sourceRef)
        require(bound.engine == source.engine && bound.repositoryId == repository && bound.providerId == source.sourceId && ref.kind in source.contentKinds)
    }
    override fun toString(): String = "SourceCatalogOrigin"
}

internal class InvalidSourceCatalogResult : IllegalArgumentException("Source returned invalid catalogue content")
private val SOURCE_ORDINAL = Regex("-?[0-9]+(?:\\.[0-9]+)?")
private suspend fun <T> decodeCatalog(block: suspend () -> T): T = withContext(Dispatchers.Default) {
    try { block() } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw InvalidSourceCatalogResult() }
}

internal fun JsonObject.sourceText(key: String, max: Int = 1024): String? = get(key)?.takeUnless { it == JsonNull }?.let { value ->
    val primitive = value as? JsonPrimitive ?: error("Invalid source text")
    require(primitive.isString && primitive.content.length <= max && Charsets.UTF_8.newEncoder().canEncode(primitive.content))
    primitive.content
}
internal fun JsonObject.sourceBoolean(key: String): Boolean? = get(key)?.takeUnless { it == JsonNull }?.let { value ->
    val primitive = value as? JsonPrimitive ?: error("Invalid source boolean")
    require(!primitive.isString); requireNotNull(primitive.booleanOrNull)
}
private fun JsonObject.sourceCount(key: String): Long? = get(key)?.takeUnless { it == JsonNull }?.extensionInteger(0)
private fun JsonObject.locator(): String = requireNotNull(sourceText("url", 8192) ?: sourceText("id", 8192)).also {
    require(it.isNotBlank() && it.none { character -> character < ' ' || character == '\u007f' })
}
private suspend fun JsonObject.artwork(key: String, headers: String = "coverHeaders", authority: SourceResourceAuthority? = null): SourcePageImage? {
    val url = sourceText(key, 8192)?.takeIf { it.isNotEmpty() } ?: return null
    return decodeSourcePages(JsonArray(listOf(buildJsonObject {
        put("url", url); this@artwork[headers]?.let { put("headers", it) }
    }))).single().let { SourcePageImage(it.url, it.headers, authority) }
}

private suspend fun mediaItem(origin: SourceCatalogOrigin, value: JsonElement, expected: MediaRef? = null): SourceMediaItem {
    val row = value as? JsonObject ?: error("Invalid source item")
    val locator = row.locator()
    val id = row.sourceText("id", 8192)?.takeIf { it.isNotBlank() } ?: locator
    val title = requireNotNull(row.sourceText("title")).also { require(it.isNotBlank()) }
    val type = row.sourceText("type", 32)?.lowercase()
    val kind = when (type) {
        "anime" -> MediaKind.ANIME
        "movie" -> MediaKind.MOVIE
        "tv", "series" -> MediaKind.TV
        "manga", "manhwa", "manhua", "webtoon" -> if (MediaKind.MANGA !in origin.source.contentKinds && MediaKind.COMIC in origin.source.contentKinds) MediaKind.COMIC else MediaKind.MANGA
        "comic" -> MediaKind.COMIC
        "novel" -> MediaKind.NOVEL
        null -> expected?.kind ?: origin.source.contentKinds.singleOrNull() ?: error("Ambiguous source item kind")
        else -> error("Unsupported source item kind")
    }
    val format = row.sourceText("format", 32) ?: type?.takeIf { it in setOf("manhwa", "manhua", "webtoon") }?.uppercase()
    val decodedRef = origin.ref(id, kind, format)
    // Detail payloads may omit the catalogue's classification; never transfer it to another title.
    val ref = if (decodedRef.format == null && expected?.target == decodedRef.target) decodedRef.copy(format = expected?.format) else decodedRef
    val genres = row["genres"]?.takeUnless { it == JsonNull }?.extensionArray(64)?.map { it.extensionString(256) }.orEmpty()
    val score = row["score"]?.takeUnless { it == JsonNull }?.let {
        val number = it as? JsonPrimitive ?: error("Invalid source score")
        require(!number.isString); requireNotNull(number.doubleOrNull).also { n -> require(n.isFinite() && n in 0.0..100.0) }
    }
    val aliases = mutableListOf<MediaAlias>()
    for ((field, namespace) in mapOf("anilistId" to if (kind == MediaKind.ANIME) "anilist:anime" else "anilist:manga",
        "malId" to if (kind == MediaKind.ANIME) "mal:anime" else "mal:manga")) {
        row[field]?.takeUnless { it == JsonNull }?.let {
            if (kind in setOf(MediaKind.ANIME, MediaKind.MANGA, MediaKind.NOVEL)) aliases += MediaAlias(namespace,
                JsonPrimitive(it.extensionInteger()), false, IdentityProvenance("source-claim"))
        }
    }
    if (kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV)) {
        val isTv = row.sourceBoolean("tmdbIsTv") ?: when (kind) { MediaKind.MOVIE -> false; MediaKind.TV -> true; else -> null }
        row["tmdbId"]?.takeUnless { it == JsonNull }?.let { if (isTv != null) aliases += MediaAlias(if (isTv) "tmdb:tv" else "tmdb:movie",
            JsonPrimitive(it.extensionInteger()), false, IdentityProvenance("source-claim")) }
        row.sourceText("imdbId", 32)?.let { aliases += MediaAlias("imdb", JsonPrimitive(it), false, IdentityProvenance("source-claim")) }
    }
    val adult = when {
        origin.source.visibility == "adult" -> true
        else -> row.sourceBoolean("isAdult") ?: if (origin.source.visibility == "general") false else null
    }
    return SourceMediaItem(origin.profileId, origin.configurationSha256, ref, locator, title, row.sourceText("englishTitle"), row.artwork("cover", authority = origin.resourceAuthority), row.artwork("banner", "bannerHeaders", origin.resourceAuthority),
        genres, row.sourceText("status", 64), adult, score, row.sourceText("quality", 128), row.sourceText("dubBadge", 128),
        row.sourceCount("subCount"), row.sourceCount("dubCount"), aliases, origin.resourceAuthority)
}

internal suspend fun decodeSourceMediaPage(origin: SourceCatalogOrigin, value: JsonElement): SourceMediaPage = decodeCatalog {
    // shortcut: 300 items per source page; add an explicit larger-page contract if a real provider needs it.
    val rows = if (value is JsonObject) value.getValue("items").extensionArray(300) else value.extensionArray(300)
    val more = (value as? JsonObject)?.sourceBoolean("hasMore")
    SourceMediaPage(rows.map { mediaItem(origin, it) }, more)
}

internal suspend fun decodeSourceMediaDetail(origin: SourceCatalogOrigin, value: JsonElement, expected: MediaRef? = null): SourceMediaDetail = decodeCatalog {
    expected?.let(origin::requireOwned)
    val row = value as? JsonObject ?: error("Invalid source detail")
    val item = mediaItem(origin, row, expected)
    expected?.let { require(item.ref.target == it.target) }
    val units = row["chapters"]?.takeUnless { it == JsonNull } ?: row["episodes"]?.takeUnless { it == JsonNull }
    val cast = row["cast"]?.takeUnless { it == JsonNull }?.extensionArray(128)?.map { raw ->
        val member = raw.extensionObject()
        val name = requireNotNull(member.sourceText("name", 1024)).also { require(it.isNotBlank()) }
        SourceCastMember(name, member.sourceText("role", 1024), member.artwork("image", "imageHeaders", origin.resourceAuthority),
            member.sourceText("voiceActor", 1024), member.artwork("voiceImage", "voiceImageHeaders", origin.resourceAuthority))
    }.orEmpty()
    val recommendations = row["recommendations"]?.takeUnless { it == JsonNull }?.extensionArray(300)
        ?.map { mediaItem(origin, it) }?.distinctBy { it.ref.target }.orEmpty()
    SourceMediaDetail(item, row.sourceText("description", 128 * 1024), row.sourceText("author", 4096), row.sourceText("artist", 4096),
        units?.let { decodeSourceMediaUnits(origin, item.ref, it) }, cast, recommendations, row.sourceCount("omittedRecommendations") ?: 0,
        reportedContentClassification((row["contentRating"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull,
            origin.source.name, "source-reported",
            (row["contentRatingRegion"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull))
}

internal suspend fun decodeSourceMediaUnits(origin: SourceCatalogOrigin, media: MediaRef, value: JsonElement): List<SourceMediaUnit> = decodeCatalog {
    origin.requireOwned(media)
    val video = media.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV)
    val units = value.extensionArray(20_000).map { raw ->
        val row = raw as? JsonObject ?: error("Invalid source unit")
        val locator = row.locator()
        val id = row.sourceText("id", 8192)?.takeIf { it.isNotBlank() } ?: locator
        val scanlator = row.sourceText("scanlator", 1024)
        val ordinal = row["number"]?.takeUnless { it == JsonNull }?.let {
            val primitive = it as? JsonPrimitive ?: error("Invalid source ordinal")
            primitive.content.also { text -> require(text.length <= 64 && SOURCE_ORDINAL.matches(text)) }
        }
        val season = row.sourceCount("season")
        val nativeComics = origin.source is NativeSourceDescription && origin.source.engine == "mihon"
        if (nativeComics) require(EXTENSION_HASH.matches(id)) { "Invalid native Comics chapter identity" }
        val identity = if (video) listOf(JsonPrimitive("video-unit-v1"), JsonPrimitive(id),
            season?.let(::JsonPrimitive) ?: JsonNull, ordinal?.let(::JsonPrimitive) ?: JsonNull, scanlator?.let(::JsonPrimitive) ?: JsonNull)
        else if (nativeComics) listOf(JsonPrimitive("mihon-unit-v1"), JsonPrimitive(id), scanlator?.let(::JsonPrimitive) ?: JsonNull)
        else listOf(JsonPrimitive(id), JsonPrimitive(locator), scanlator?.let(::JsonPrimitive) ?: JsonNull)
        val unitId = "u-" + extensionSha256(extensionCanonical(JsonArray(identity)))
        SourceMediaUnit(origin.profileId, origin.configurationSha256, media, unitId, locator, row.sourceText("title")?.takeIf { it.isNotBlank() } ?: "Untitled unit", ordinal,
            season, scanlator, row.sourceText("date", 256), row.artwork("thumbnail", "thumbnailHeaders", origin.resourceAuthority),
            row.sourceText("description", 128 * 1024), row.sourceBoolean("filler"), row.sourceText("unavailable", 1024), origin.resourceAuthority)
    }
    // Reused IDs with different locators are ambiguous; keep them separate rather than guessing a resume match.
    val ambiguous = if (video) units.groupBy { it.unitId }.filterValues { group -> group.map { it.locator }.distinct().size > 1 }.keys else emptySet()
    units.map { unit ->
        if (unit.unitId !in ambiguous) unit else {
            val id = "u-" + extensionSha256(extensionCanonical(JsonArray(listOf(JsonPrimitive(unit.unitId), JsonPrimitive(unit.locator)))))
            SourceMediaUnit(unit.profileId, unit.configurationSha256, unit.media, id, unit.locator, unit.title, unit.ordinal,
                unit.season, unit.scanlator, unit.date, unit.thumbnail, unit.description, unit.filler, unit.unavailable, unit.authority)
        }
    }.distinctBy { it.unitId }.let { if (video) orderedSourceVideoUnits(it) else it }
}
