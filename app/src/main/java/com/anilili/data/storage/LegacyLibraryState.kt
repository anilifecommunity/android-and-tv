package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.model.MediaRef
import kotlinx.serialization.json.*

/** Exactly the private roles consumed by this compatible display view, excluding delivery state. */
internal val LEGACY_VIEW_ROLES = setOf("unit", "member", "list-alias", "saved", "history", "watched", "list-create", "list-delete",
    "list-add", "list-remove", "remote-status", "remote-score", "dismissal", "pending", "activity")

/** Reuse the existing Int boundary; source aliases never rename a canonical title. */
internal fun MediaRef.legacyFacadeIdOrNull(): Int? {
    val source = sourceRef
    val candidate = anilistAnimeIdOrNull() ?: if (source?.engine == "anilife" && source.repositoryId == "builtin-v1") {
        when (source.providerId) {
            "onepace" -> (-1_000_000_000).takeIf { source.stableItemId == "onepace" }
            "hanime" -> source.stableItemId.toLongOrNull()?.takeIf { it in 1..2_147_483_648L }?.let { (-it).toInt() }
            else -> null
        }
    } else null
    return candidate?.takeIf { it != 0 && legacyAndroidAnimeRef(it).target == target }
}

/** Facade view reconstructed from typed records, never from immutable recovery sections. */
internal data class LegacyLibraryState(
    val watchlist: List<WatchlistEntry>,
    val history: List<HistoryEntry>,
    val watched: List<WatchedEntry>,
    val customLists: List<CustomList>,
    val customListOps: CustomListOps,
    val remoteStatuses: List<RemoteListStatus>,
    val remoteScores: List<RemoteListScore>,
    val dismissals: List<DismissedRemoteRow>,
    val pendingSavedSync: List<Int>,
    val activityDays: Map<Long, Int>,
)

internal fun MediaDatabase.Transaction.legacyLibraryState(): LegacyLibraryState {
    check(migrationComplete(LEGACY_RICH_MIGRATION)) { "Local anime library is not ready" }
    val local = buildList {
        for (role in LEGACY_VIEW_ROLES) {
            var after: String? = null
            while (true) {
                val page = animeLocalRoleRows(role, after)
                addAll(page)
                if (page.size < 1000) break
                after = page.last().key
            }
        }
    }.map { it.value }.groupBy { it.getValue("role").jsonPrimitive.content }
    fun rows(role: String) = local[role].orEmpty().sortedBy { it["position"]?.jsonPrimitive?.int ?: 0 }
    val cache = mutableMapOf<Pair<LocalCollection, String>, JsonObject>()
    fun stored(collection: LocalCollection, key: String) = cache.getOrPut(collection to key) {
        requireNotNull(entity(collection, key)) { "Local anime record is missing its typed state" }.value
    }
    fun JsonObject.id() = getValue("animeId").jsonPrimitive.int
    fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    fun JsonObject.optional(key: String) = getValue(key).jsonPrimitive.contentOrNull
    fun JsonObject.mediaKey() = "ANIME:" + storageJson.decodeFromJsonElement<com.anilili.data.model.MediaRef>(getValue("ref")).mediaKey
    fun JsonObject.library() = stored(LocalCollection.LIBRARY, mediaKey())
    fun JsonObject.progress(unitId: String) = stored(LocalCollection.PROGRESS, "${mediaKey()}:unit:$unitId")
    fun card(row: JsonObject, addedAt: Long) = WatchlistEntry(row.id(), row.text("title"), row.optional("poster"),
        row.optional("format"), row["averageScore"]?.jsonPrimitive?.intOrNull, addedAt)
    fun operations(role: String) = rows(role).groupBy { it.text("name") }.mapValues { (_, members) -> members.map { it.id() } }
    val units = rows("unit").groupBy { it.id() }
    val members = rows("member").associateBy { "${it.text("parentId")}:${it.mediaKey()}" }
    fun listMembers(id: String): List<WatchlistEntry> = buildList {
        var offset = 0
        while (true) {
            val page = orderedLists(id, limit = 1000, offset = offset)
            for (member in page) {
                val addedAt = member.value.getValue("addedAt").jsonPrimitive.long
                val annotation = members[member.key]
                if (annotation != null) add(card(annotation, addedAt))
                else {
                    val ref = requireNotNull(member.ref)
                    val candidate = ref.legacyFacadeIdOrNull()
                    // The Int facade cannot represent other kinds/origins; their canonical rows remain untouched.
                    if (candidate == null) continue
                    val metadata = stored(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")
                    add(WatchlistEntry(candidate, metadata.getValue("title").jsonPrimitive.content,
                        metadata["poster"]?.jsonPrimitive?.contentOrNull, ref.format, addedAt = addedAt))
                }
            }
            if (page.size < 1000) break
            offset += page.size
        }
    }
    val aliases = rows("list-alias").distinctBy { it.text("parentId") }
    return LegacyLibraryState(
        watchlist = rows("saved").map { card(it, it.library().getValue("savedAt").jsonPrimitive.long) },
        history = rows("history").map { row ->
            val metadata = row.library()
            val currentId = metadata.getValue("currentUnitId").jsonPrimitive.content
            require(currentId.startsWith("legacy-episode:"))
            val current = row.progress(currentId)
            val flags = units[row.id()].orEmpty()
            fun numbers(field: String) = flags.filter { it.getValue(field).jsonPrimitive.boolean }
                .map { it.text("unitId").removePrefix("legacy-episode:").toDouble() }.toSet()
            val resumes = flags.filter { it.optional("resumeKey") != null }.associate { flag ->
                val progress = flag.progress(flag.text("unitId"))
                flag.text("resumeKey") to EpisodeResume(progress["positionMs"]?.jsonPrimitive?.longOrNull ?: 0,
                    progress["durationMs"]?.jsonPrimitive?.longOrNull ?: 0)
            }
            HistoryEntry(row.id(), row.text("title"), row.optional("poster"), currentId.removePrefix("legacy-episode:").toDouble(),
                row.optional("episodeTitle"), row.text("provider"), row.text("category"),
                current["positionMs"]?.jsonPrimitive?.longOrNull ?: 0, current["durationMs"]?.jsonPrimitive?.longOrNull ?: 0,
                row.getValue("updatedAt").jsonPrimitive.long, numbers("watched"), row.getValue("fromRemote").jsonPrimitive.boolean,
                resumes, metadata["legacyWatchedBefore"]?.jsonPrimitive?.contentOrNull?.toDouble(), numbers("unwatched"))
        }.let(::sortHistoryLatestFirst),
        watched = rows("watched").map { row -> WatchedEntry(row.id(), row.text("title"), row.optional("poster"), row.optional("format"),
            row["averageScore"]?.jsonPrimitive?.intOrNull, row["episodes"]?.jsonPrimitive?.intOrNull,
            row.library().getValue("watchedAt").jsonPrimitive.long) },
        customLists = aliases.sortedBy { alias ->
            stored(LocalCollection.LIST, alias.text("parentId"))["position"]?.jsonPrimitive?.long ?: alias.getValue("position").jsonPrimitive.long
        }.map { alias ->
            val id = alias.text("parentId")
            val list = stored(LocalCollection.LIST, id)
            CustomList(list.getValue("name").jsonPrimitive.content, listMembers(id), list.getValue("createdAt").jsonPrimitive.long)
        },
        customListOps = CustomListOps(rows("list-create").map { it.text("name") }, rows("list-delete").map { it.text("name") },
            operations("list-add"), operations("list-remove")),
        remoteStatuses = rows("remote-status").map { RemoteListStatus(it.id(), it.text("status")) },
        remoteScores = rows("remote-score").map { RemoteListScore(it.id(), it.getValue("score").jsonPrimitive.double) },
        dismissals = rows("dismissal").map { DismissedRemoteRow(it.id(), it["progressAtDismissal"]?.jsonPrimitive?.intOrNull) },
        pendingSavedSync = rows("pending").map { it.id() },
        activityDays = rows("activity").associate { it.getValue("day").jsonPrimitive.long to it.getValue("count").jsonPrimitive.int },
    )
}
