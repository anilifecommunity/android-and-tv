package com.anilili.data.backup

import com.anilili.data.model.MediaKind
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.reading.READER_PREFERENCE_FIELDS
import com.anilili.data.reading.ReaderTapLayout
import com.anilili.data.storage.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Device-independent media state. Credentials, private source locators and downloaded bytes stay out. */
@Serializable
data class MediaBackup(val rows: List<BackupMediaRow> = emptyList(), val listKinds: List<BackupListKinds> = emptyList()) {
    override fun toString() = "MediaBackup"
    internal fun describe(): String = buildList {
        val titles = rows.count { it.collection == "LIBRARY" }
        val positions = rows.count { it.collection == "READING_POSITION" }
        val lists = rows.count { it.collection == "LIST" || it.collection == "GROUP" }
        if (titles > 0) add("$titles title${if (titles == 1) "" else "s"}")
        if (positions > 0) add("$positions reading position${if (positions == 1) "" else "s"}")
        if (lists > 0) add("$lists list${if (lists == 1) "" else "s"}")
    }.joinToString(" · ")
}

@Serializable
data class BackupMediaRow(val collection: String, val value: JsonObject) {
    override fun toString() = "BackupMediaRow"
}

/** Store the logical list ID, never a hash derived from another device's profile/account scope. */
@Serializable
data class BackupListKinds(val listId: String, val kinds: List<MediaKind>)

internal class PreparedMediaBackup(val rows: List<LocalEntity>, val listKinds: List<BackupListKinds>) {
    val sourceTitles get() = rows.mapNotNull { it.ref }.filter { it.sourceRef != null }.distinctBy { it.target }
    override fun toString() = "PreparedMediaBackup"
}

private val backupCollections = setOf(LocalCollection.LIBRARY, LocalCollection.PROGRESS, LocalCollection.READING_POSITION,
    LocalCollection.LIST, LocalCollection.GROUP, LocalCollection.LIST_MEMBER, LocalCollection.GROUP_MEMBER,
    LocalCollection.PORTABLE_SETTING, LocalCollection.LOCAL_SETTING, LocalCollection.ANIME_LOCAL)
private val backupAnimeRoles = setOf("saved", "watched", "history", "unit", "member", "list-alias", "activity")
private val readerOverride = Regex("reader(?:Fit|Mode)-[0-9a-f]{64}")
private const val MAX_BACKUP_ROWS = 20_000

/** Validate the entire typed graph before any settings, credentials or media are changed. */
internal fun MediaBackup.prepare(): PreparedMediaBackup {
    require(rows.size + listKinds.size <= MAX_BACKUP_ROWS) { "Too many backup records" }
    var bytes = 0L
    val entities = rows.map { row ->
        bytes += row.value.toString().toByteArray(Charsets.UTF_8).size.toLong() + row.collection.length
        require(bytes <= AppBackup.MAX_SOURCE_BYTES) { "Backup is too large" }
        val collection = LocalCollection.entries.firstOrNull { it.name == row.collection }
        require(collection in backupCollections) { "Unsupported backup collection" }
        // Freeze caller-owned JSON containers as well as validating values.
        withoutLegacyTrackerCache(LocalEntity(requireNotNull(collection),
            storageJson.parseToJsonElement(row.value.toString()).jsonObject).also(::validateBackupEntity))
    }
    require(entities.distinctBy { it.collection to it.key }.size == entities.size) { "Duplicate backup records" }
    val byKey = entities.associateBy { it.collection to it.key }
    fun requireRow(collection: LocalCollection, key: String) = requireNotNull(byKey[collection to key]) { "Incomplete backup relationships" }
    for (row in entities) {
        when (row.collection) {
            LocalCollection.LIST_MEMBER -> requireRow(LocalCollection.LIST, requireNotNull(row.parentId))
            LocalCollection.GROUP_MEMBER -> requireRow(LocalCollection.GROUP, requireNotNull(row.parentId))
            LocalCollection.ANIME_LOCAL -> {
                val role = row.value.getValue("role").jsonPrimitive.content
                val ref = row.ref
                if (role in setOf("saved", "watched", "history")) {
                    val library = requireRow(LocalCollection.LIBRARY, "${ref!!.kind}:${ref.mediaKey}")
                    if (role != "history") require(library.value[if (role == "saved") "savedAt" else "watchedAt"]?.jsonPrimitive?.longOrNull != null)
                }
                if (role == "history") {
                    val library = requireRow(LocalCollection.LIBRARY, "${ref!!.kind}:${ref.mediaKey}")
                    val unit = library.value.getValue("currentUnitId").jsonPrimitive.content
                    require(unit.startsWith("legacy-episode:") && legacyOrdinal(unit.removePrefix("legacy-episode:").toDouble()) == unit.removePrefix("legacy-episode:"))
                    requireRow(LocalCollection.PROGRESS, "${ref.kind}:${ref.mediaKey}:unit:$unit")
                }
                if (role == "unit") requireRow(LocalCollection.PROGRESS,
                    "${ref!!.kind}:${ref.mediaKey}:unit:${row.value.getValue("unitId").jsonPrimitive.content}")
                if (role == "list-alias") require(requireRow(LocalCollection.LIST, requireNotNull(row.parentId)).value["createdAt"]?.jsonPrimitive?.longOrNull != null)
                if (role == "member") require(requireRow(LocalCollection.LIST_MEMBER, "${row.parentId}:${ref!!.kind}:${ref.mediaKey}").value["addedAt"]?.jsonPrimitive?.longOrNull != null)
            }
            else -> Unit
        }
    }
    require(listKinds.distinctBy { it.listId }.size == listKinds.size) { "Duplicate list format controls" }
    listKinds.forEach { control ->
        validateLocalId(control.listId)
        requireRow(LocalCollection.LIST, control.listId)
        require(control.kinds.isNotEmpty() && control.kinds.size <= MediaKind.entries.size && control.kinds.distinct().size == control.kinds.size)
    }
    return PreparedMediaBackup(entities, listKinds.map { it.copy(kinds = it.kinds.toList()) })
}

/** V1 cards/history use the original typed importer, including fractional clocks and explicit unread marks. */
internal fun BackupDocument.prepareLegacyMedia(profileId: String): PreparedMediaBackup {
    require(media == null)
    fun setting(name: String): String? = settings[name]?.jsonPrimitive?.let { require(it.isString); it.content }
    val snapshot = captureLegacyMedia(mapOf(
        "watchlist" to legacyJson.encodeToString(watchlist),
        "history" to legacyJson.encodeToString(history.filterNot { it.fromRemote }),
        "local_watched" to legacyJson.encodeToString(watched),
        "custom_lists" to legacyJson.encodeToString(customLists),
    ), libraryViewNames = setting("library_view_names"), hiddenCustomListKeys = setting("hidden_library_custom_list_keys"))
    return MediaBackup(projectLegacyBackup(profileId, snapshot).mapNotNull { row ->
        exportBackupEntity(row)?.let { BackupMediaRow(row.collection.name, it) }
    }).prepare()
}

private fun validateBackupEntity(row: LocalEntity) {
    when (row.collection) {
        LocalCollection.ANIME_LOCAL -> {
            require(row.value.getValue("role").jsonPrimitive.content in backupAnimeRoles) { "Private tracker state is not backup media" }
            require(row.value["fromRemote"]?.jsonPrimitive?.booleanOrNull != true) { "Remote history is not local backup history" }
        }
        LocalCollection.LIBRARY -> if (row.ref?.sourceRef != null) require("poster" !in row.value || row.value["poster"] == JsonNull) {
            "Source access details are not backup media"
        }
        LocalCollection.GROUP -> require("coverAssetId" !in row.value || row.value["coverAssetId"] == JsonNull) {
            "Local cover files are not included in this backup"
        }
        LocalCollection.LOCAL_SETTING -> {
            val key = row.key
            val value = row.value.getValue("value")
            when {
                key == "hiddenLibraryListIds" -> Unit // LocalEntity validates every logical ID.
                key == "libraryViewNames" -> require(value.jsonPrimitive.content.length <= 2048)
                readerOverride.matches(key) -> Unit // LocalEntity validates fit/direction values.
                key == "readerPreferences" -> {
                    val root = storageJson.parseToJsonElement(value.jsonPrimitive.content).jsonObject
                    require(root.keys.all { it == "defaults" }) { "Unknown reader backup field" }
                    val defaults = root["defaults"]?.jsonObject.orEmpty()
                    defaults.forEach { (field, payload) ->
                        val definition = requireNotNull(READER_PREFERENCE_FIELDS[field]) { "Unknown reader preference" }
                        val scalar = payload as? JsonPrimitive ?: error("Invalid reader preference")
                        require(definition.valid(scalar)) { "Invalid reader preference" }
                        if (field in setOf("tapZonesPaged", "tapZonesScroll") && scalar.content.isNotEmpty()) {
                            // Canonicalize nested input so unknown fields/private strings cannot travel in tap layouts.
                            require(storageJson.parseToJsonElement(ReaderTapLayout.decode(scalar.content, field == "tapZonesScroll").encode()) ==
                                storageJson.parseToJsonElement(scalar.content)) { "Invalid reader tap layout" }
                        }
                    }
                }
                else -> error("Unsupported local backup setting")
            }
        }
        else -> Unit
    }
}

/** One database read transaction gives the file a consistent media view, including exact local positions. */
internal fun MediaDatabase.Transaction.exportMediaBackup(account: AccountScope): MediaBackup {
    requireAccountScope(account)
    val result = mutableListOf<BackupMediaRow>()
    val kinds = mutableListOf<BackupListKinds>()
    var bytes = 0L
    for (collection in backupCollections) {
        // Android settings have one live owner, SettingsStore, carried by BackupDocument.settings.
        // These native portable rows are original migration projections, not current preferences.
        // Keep accepting historical v2 input rows without exporting stale copies as live state.
        if (collection == LocalCollection.PORTABLE_SETTING) continue
        var offset = 0
        while (true) {
            val page = entities(collection, limit = 1000, offset = offset)
            for (row in page) {
                val exported = exportBackupEntity(row) ?: continue
                bytes += exported.toString().toByteArray(Charsets.UTF_8).size.toLong()
                require(bytes <= AppBackup.MAX_SOURCE_BYTES && result.size < MAX_BACKUP_ROWS) { "Backup is too large" }
                result += BackupMediaRow(collection.name, exported)
                if (collection == LocalCollection.LIST) {
                    val key = listKindsSettingKey(account.profileId, account.binding?.scope ?: "guest", row.key)
                    entity(LocalCollection.LOCAL_SETTING, key)?.let { control ->
                        kinds += BackupListKinds(row.key, control.value.getValue("value").jsonArray.map { MediaKind.valueOf(it.jsonPrimitive.content) })
                    }
                }
            }
            if (page.size < 1000) break
            offset += page.size
        }
    }
    return MediaBackup(result, kinds).also { it.prepare() }
}

private fun exportBackupEntity(row: LocalEntity): JsonObject? {
    if (row.collection == LocalCollection.ANIME_LOCAL &&
        (row.value.getValue("role").jsonPrimitive.content !in backupAnimeRoles || row.value["fromRemote"]?.jsonPrimitive?.booleanOrNull == true)) return null
    if (row.collection == LocalCollection.LOCAL_SETTING && row.key != "readerPreferences" &&
        !readerOverride.matches(row.key)) return null
    var value = withoutLegacyTrackerCache(row).value
    if (row.collection == LocalCollection.LIBRARY && row.ref?.sourceRef != null) value = JsonObject(value - "poster")
    if (row.collection == LocalCollection.GROUP) value = JsonObject(value - "coverAssetId")
    // Only the declared display fields can leave this device; a future private reader field is never copied implicitly.
    if (row.collection == LocalCollection.LOCAL_SETTING && row.key == "readerPreferences") {
        val raw = storageJson.parseToJsonElement(value.getValue("value").jsonPrimitive.content).jsonObject
        val defaults = raw["defaults"]?.jsonObject.orEmpty().filterKeys { it in READER_PREFERENCE_FIELDS }
        value = JsonObject(value + ("value" to JsonPrimitive(buildJsonObject { put("defaults", JsonObject(defaults)) }.toString())))
    }
    validateBackupEntity(LocalEntity(row.collection, value))
    return value
}

/** AniList/MAL cached fields are not local title choices; source-native statuses stay local. */
private fun withoutLegacyTrackerCache(row: LocalEntity): LocalEntity {
    if (row.collection != LocalCollection.LIBRARY) return row
    val ref = row.ref ?: return row
    val id = ref.anilistAnimeIdOrNull() ?: return row
    if (id <= 0 || ref.target != legacyAndroidAnimeRef(id).target) return row
    return LocalEntity(row.collection, JsonObject(row.value - setOf("status", "score")))
}
