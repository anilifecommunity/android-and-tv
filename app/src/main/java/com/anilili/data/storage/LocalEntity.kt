package com.anilili.data.storage

import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaUnitRef
import com.anilili.data.model.ReadingDownload
import com.anilili.data.model.READING_DOWNLOAD_HASH
import com.anilili.data.extensions.extensionCanonical
import com.anilili.data.extensions.extensionSha256
import java.net.URI
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

internal enum class LocalCollection(val table: String, val fields: Set<String>, val portable: Boolean = true) {
    LIBRARY("library_items", setOf("ref", "title", "poster", "isAdult", "savedAt", "watchedAt", "status", "score", "currentUnitId", "updatedAt", "legacyWatchedBefore")),
    SOURCE_BINDING("source_bindings", setOf("ref", "payload"), false),
    PROGRESS("unit_progress", setOf("ref", "unitId", "displayOrdinal", "sourceOrdinal", "sourceSeason", "absoluteOrdinal", "positionMs", "durationMs", "completed", "readingPage", "readingFraction", "textOffset", "sectionId", "updatedAt")),
    READING_POSITION("reading_positions", setOf("ref", "unitId", "position", "total", "markedRead", "pageFraction", "updatedAt", "novelImageAnchor", "novelTextRevision"), false),
    READING_DOWNLOAD("reading_downloads", setOf("id", "ref", "unitId", "sourceOwnerKey", "seriesTitle", "title", "status", "folderId", "createdAt",
        "sourceOrdinal", "pageCount", "pagesDone", "bytes", "artifactSha256", "failure", "isAdult", "groupId", "cleanupPending", "cleanupAttemptedAt"), false),
    LIST("custom_lists", setOf("id", "name", "position", "createdAt", "updatedAt")),
    GROUP("groups", setOf("id", "name", "position", "coverMode", "coverAssetId", "createdAt", "updatedAt")),
    LIST_MEMBER("list_memberships", setOf("parentId", "ref", "position", "addedAt", "updatedAt")),
    GROUP_MEMBER("group_memberships", setOf("parentId", "ref", "position", "addedAt", "updatedAt")),
    PORTABLE_SETTING("portable_settings", setOf("key", "value")),
    LOCAL_SETTING("local_settings", setOf("key", "value"), false),
    ANIME_LOCAL("anime_local", LEGACY_LOCAL_FIELDS, false),
}

/** Portable collections exclude credentials; encrypted source bindings remain device-local. */
internal data class LocalEntity(val collection: LocalCollection, val value: JsonObject) {
    val ref = value["ref"]?.let { storageJson.decodeFromJsonElement<MediaRef>(it) }
    val parentId = value["parentId"]?.jsonPrimitive?.content?.also(::validateLocalId)
    val key: String = when (collection) {
        LocalCollection.LIBRARY, LocalCollection.SOURCE_BINDING -> requireNotNull(ref).target.let { "${it.kind}:${it.mediaKey}" }
        LocalCollection.PROGRESS, LocalCollection.READING_POSITION -> {
            val unit = MediaUnitRef(requireNotNull(ref).target, value.getValue("unitId").jsonPrimitive.content)
            "${unit.media.kind}:${unit.media.mediaKey}:unit:${unit.unitId}"
        }
        LocalCollection.LIST_MEMBER, LocalCollection.GROUP_MEMBER ->
            requireNotNull(ref).target.let { "${requireNotNull(parentId)}:${it.kind}:${it.mediaKey}" }
        LocalCollection.LIST, LocalCollection.GROUP -> value.getValue("id").jsonPrimitive.content.also(::validateLocalId)
        LocalCollection.READING_DOWNLOAD -> value.getValue("id").jsonPrimitive.let { require(it.isString && READING_DOWNLOAD_HASH.matches(it.content)); it.content }
        LocalCollection.PORTABLE_SETTING, LocalCollection.LOCAL_SETTING -> value.getValue("key").jsonPrimitive.content
        LocalCollection.ANIME_LOCAL -> legacyLocalKey(value)
    }

    init {
        require(value.keys.all { it in collection.fields } && key.length in 1..512)
        require(value.toString().toByteArray(Charsets.UTF_8).size <= MAX_ENTITY_BYTES)
        if (collection == LocalCollection.SOURCE_BINDING) {
            require(ref?.sourceRef != null)
            val encrypted = value.getValue("payload").jsonPrimitive
            require(encrypted.isString && encrypted.content.length in 1..180_000 &&
                encrypted.content.all { it.code in 33..126 && (it.isLetterOrDigit() || it in "+/=:") })
            val parts = encrypted.content.split(':')
            val offset = if (parts.size == 3 && parts[0] == "s") 1 else 0
            require(parts.size == offset + 2 && parts[offset].length == 16 && parts.last().length >= 24)
        }
        if (collection == LocalCollection.READING_DOWNLOAD) storageJson.decodeFromJsonElement<ReadingDownload>(value)
        for (field in setOf("positionMs", "durationMs", "readingPage", "textOffset", "sourceSeason", "position", "addedAt", "createdAt", "updatedAt", "savedAt", "watchedAt")) {
            value[field]?.takeUnless { it == JsonNull }?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.longOrNull?.let { n -> n in 0..MAX_JSON_INTEGER } == true) }
        }
        value["readingFraction"]?.takeUnless { it == JsonNull }?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.doubleOrNull?.let { n -> n.isFinite() && n in 0.0..1.0 } == true) }
        value["score"]?.takeUnless { it == JsonNull }?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.doubleOrNull?.let { n -> n.isFinite() && n in 0.0..10.0 } == true) }
        value["completed"]?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null) }
        if (collection == LocalCollection.READING_POSITION) {
            val kind = requireNotNull(ref).kind
            require(kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL))
            val position = value.getValue("position").jsonPrimitive
            val total = value.getValue("total").jsonPrimitive
            require(!position.isString && !total.isString)
            require(total.longOrNull?.let { it in 0..Int.MAX_VALUE.toLong() } == true)
            val last = if (kind == MediaKind.NOVEL) total.long else maxOf(0, total.long - 1)
            require(kind != MediaKind.NOVEL || total.long in setOf(0L, 1000L))
            require(position.longOrNull?.let { it in 0..last } == true)
            value["markedRead"]?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null) }
            value["pageFraction"]?.let {
                require(kind != MediaKind.NOVEL && total.long > 0 && !it.jsonPrimitive.isString &&
                    it.jsonPrimitive.doubleOrNull?.let { n -> n.isFinite() && n in 0.0..1.0 } == true)
            }
            require(("novelImageAnchor" in value) == ("novelTextRevision" in value))
            value["novelImageAnchor"]?.let {
                require(kind == MediaKind.NOVEL && total.long == 1000L && it.jsonPrimitive.isString &&
                    com.anilili.data.reading.parseImageReadingAnchor(it.jsonPrimitive.content) != null)
                val revision = value.getValue("novelTextRevision").jsonPrimitive
                require(revision.isString && Regex("text-sha256-[0-9a-f]{64}").matches(revision.content))
            }
        }
        value["isAdult"]?.takeUnless { it == JsonNull }?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null) }
        for (field in setOf("poster", "status", "currentUnitId", "displayOrdinal", "absoluteOrdinal", "sourceOrdinal", "sectionId", "coverMode", "coverAssetId")) {
            value[field]?.takeUnless { it == JsonNull }?.let { require(it.jsonPrimitive.isString && it.jsonPrimitive.content.length <= 2048) }
        }
        for (field in setOf("displayOrdinal", "absoluteOrdinal", "legacyWatchedBefore")) value[field]?.takeUnless { it == JsonNull }?.let {
            require(it.jsonPrimitive.isString)
            require(it.jsonPrimitive.content.length <= 64 && Regex("-?[0-9]+(?:\\.[0-9]+)?").matches(it.jsonPrimitive.content))
        }
        value["sourceOrdinal"]?.takeUnless { it == JsonNull }?.let { require(it.jsonPrimitive.content.length <= 128) }
        for (field in setOf("title", "name")) value[field]?.let { require(it.jsonPrimitive.isString && it.jsonPrimitive.content.length in 1..1024) }
        value["coverAssetId"]?.takeUnless { it == JsonNull }?.let { validateLocalId(it.jsonPrimitive.content) }
        if (collection == LocalCollection.LIBRARY) require("title" in value)
        if (collection in setOf(LocalCollection.LIST, LocalCollection.GROUP)) require("name" in value)
        if (collection == LocalCollection.PORTABLE_SETTING) validatePortableSetting(key, value.getValue("value"))
        if (collection == LocalCollection.LOCAL_SETTING) {
            require(key in LOCAL_SETTING_KEYS || READER_FIT_SETTING.matches(key) || READER_MODE_SETTING.matches(key) || LIST_KINDS_SETTING.matches(key) || TRACKER_PROOF_SETTING.matches(key) || PHYSICAL_PROGRESS_SETTING.matches(key) || EXTERNAL_RETURN_SETTING.matches(key) || WATCHED_UPLOAD_SETTING.matches(key) || DEVICE_LIST_SETTING.matches(key))
            if (TRACKER_PROOF_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.let { it.isString && TRACKER_KEY_PATTERN.matches(it.content) })
            if (PHYSICAL_PROGRESS_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.let { it.isString && it.content.toLongOrNull()?.let { generation -> generation >= 0 } == true })
            if (EXTERNAL_RETURN_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.let { it.isString && it.content == "applied" })
            if (WATCHED_UPLOAD_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.let { it.isString && it.content == "approved" })
            if (key == "hiddenLibraryListIds") {
                val ids = value.getValue("value").jsonArray
                ids.forEach { require(it.jsonPrimitive.isString); validateLocalId(it.jsonPrimitive.content) }
            } else if (DEVICE_LIST_SETTING.matches(key)) {
                val ids = value.getValue("value").jsonArray
                require(ids.size <= 20_000 && ids.all { !it.jsonPrimitive.isString && it.jsonPrimitive.intOrNull != null })
            } else if (LIST_KINDS_SETTING.matches(key)) {
                val kinds = value.getValue("value").jsonArray
                require(kinds.size in 1..MediaKind.entries.size && kinds.distinct().size == kinds.size)
                kinds.forEach { require(it.jsonPrimitive.isString && MediaKind.entries.any { kind -> kind.name == it.jsonPrimitive.content }) }
            } else {
                require(value.getValue("value").jsonPrimitive.isString)
                if (READER_FIT_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.content in setOf("contain", "width", "height", "original", "smart"))
                if (READER_MODE_SETTING.matches(key)) require(value.getValue("value").jsonPrimitive.content in setOf("ltr", "rtl", "vertical_paged", "vertical", "webtoon"))
            }
        }
    }

    fun portableValue(): JsonObject {
        require(collection.portable)
        val portable = value.filter { (field, payload) ->
            field != "legacyWatchedBefore" && (field != "poster" || payload == JsonNull || runCatching {
                URI(payload.jsonPrimitive.content).let { it.scheme == "https" && it.host != null && it.userInfo == null }
            }.getOrDefault(false))
        }
        if (ref == null) return JsonObject(portable)
        // A cloud reference retains the canonical/source identity; secondary tracker evidence stays local.
        val aliases = if (ref.mediaKey.startsWith("src-")) emptyList() else ref.aliases.filter { alias ->
            alias.verified && when (alias.namespace) {
                "anilist:anime", "anilist:manga" -> ref.mediaKey == "al-${alias.id.content}"
                "tmdb:movie" -> ref.mediaKey == "tmdb-movie-${alias.id.content}"
                "tmdb:tv" -> ref.mediaKey == "tmdb-tv-${alias.id.content}"
                else -> false
            }
        }
        return JsonObject(portable + ("ref" to storageJson.encodeToJsonElement(ref.copy(aliases = aliases))))
    }
}

internal val storageJson = Json { encodeDefaults = true }
internal const val MAX_ENTITY_BYTES = 262144
internal const val MAX_OPERATION_BYTES = 10240
internal const val MAX_JSON_INTEGER = 9_007_199_254_740_991L
private val LOCAL_ID = Regex("[A-Za-z0-9._-]{1,128}")
internal fun validateLocalId(id: String) { require(LOCAL_ID.matches(id)) }
internal fun listKindsSettingKey(profile: String, scope: String, id: String): String {
    validateLocalId(profile); validateLocalId(id)
    return "listKinds-" + extensionSha256(extensionCanonical(JsonArray(listOf("source-list-kinds-v1", profile, scope, id).map(::JsonPrimitive))))
}
private val LOCAL_SETTING_KEYS = setOf("libraryViewNames", "hiddenLibraryListIds", "selectedMediaMode", "selectedStreamingFilter", "selectedReadingFilter", "readerPreferences")
private val READER_FIT_SETTING = Regex("readerFit-[0-9a-f]{64}")
private val READER_MODE_SETTING = Regex("readerMode-[0-9a-f]{64}")
private val DEVICE_LIST_SETTING = Regex("deviceList-[0-9a-f]{64}")
internal fun deviceListSettingKey(profile: String, scope: String, id: String) =
    "deviceList-" + listKindsSettingKey(profile, scope, id).substringAfter('-')

private val LIST_KINDS_SETTING = Regex("listKinds-[0-9a-f]{64}")
private val BOOLEAN_SETTINGS = setOf("autoPlayNext", "autoSkipIntro", "skipFiller", "showSkipButton", "subtitlesOnDub", "showSubtitlesByDefault", "hideAdultContent", "displayRelatedManga", "blurSpoilers")

internal fun validatePortableSetting(key: String, value: JsonElement) {
    val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Portable setting must be a scalar")
    require(primitive != JsonNull)
    when (key) {
        in BOOLEAN_SETTINGS -> require(!primitive.isString && primitive.booleanOrNull != null)
        "titleLanguage" -> require(primitive.isString && primitive.content in setOf("english", "romaji", "native"))
        "defaultAudioMode" -> require(primitive.isString && primitive.content in setOf("SUB", "DUB"))
        "defaultQuality" -> require(primitive.isString && primitive.content in setOf("auto", "360p", "480p", "720p", "1080p"))
        "preferredSubLanguage", "secondChoiceSubtitles" -> require(primitive.isString && primitive.content.length in 2..32)
        "themePreset" -> require(primitive.isString && primitive.content.length in 1..32)
        "accentColor" -> require(primitive.isString && Regex("#[0-9a-fA-F]{6}").matches(primitive.content))
        "watchedThreshold" -> require(!primitive.isString && primitive.doubleOrNull?.let { it.isFinite() && it in 50.0..100.0 } == true)
        "skipSeconds" -> require(!primitive.isString && primitive.intOrNull?.let { it in 5..180 } == true)
        else -> throw IllegalArgumentException("Setting is not portable")
    }
}
