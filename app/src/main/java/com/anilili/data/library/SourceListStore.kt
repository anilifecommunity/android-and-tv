package com.anilili.data.library

import com.anilili.data.auth.AccountService
import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.*
import java.util.UUID
import kotlinx.serialization.json.*

internal class SourceList(val id: String, val name: String, val position: Long, val kinds: Set<MediaKind>? = null) {
    fun supports(kind: MediaKind?) = kind == null || kinds == null || kind in kinds
}
internal fun sourceListKindsFor(kind: MediaKind?): Set<MediaKind>? = when (kind) {
    null -> null
    MediaKind.ANIME -> setOf(MediaKind.ANIME)
    MediaKind.MOVIE, MediaKind.TV -> setOf(MediaKind.MOVIE, MediaKind.TV)
    MediaKind.MANGA, MediaKind.COMIC -> setOf(MediaKind.MANGA, MediaKind.COMIC)
    MediaKind.NOVEL -> setOf(MediaKind.NOVEL)
}

internal fun MediaDatabase.Transaction.editableListRows(parent: String? = null): List<LocalEntity> {
    val result = mutableListOf<LocalEntity>(); var bytes = 0L
    // shortcut: manual order edits load at most20,000 rows/8 MiB; larger collections need sparse ranks.
    while (true) {
        val page = orderedLists(parent, minOf(1000, 20_001 - result.size), result.size)
        check(result.size + page.size <= 20_000) { "This list is too large to edit" }
        bytes += page.sumOf { it.value.toString().toByteArray(Charsets.UTF_8).size.toLong() }
        check(bytes <= 8L * 1024 * 1024) { "This list is too large to edit" }
        result += page
        if (page.isEmpty()) return result
    }
}

/** Typed local categories stay independent of tracker lists and title/progress ownership. */
internal class SourceListStore(private val database: MediaDatabase) {
    private fun list(row: LocalEntity, kinds: Set<MediaKind>? = null) = SourceList(row.key, row.value.getValue("name").jsonPrimitive.content,
        row.value["position"]?.jsonPrimitive?.longOrNull ?: 0, kinds)
    private fun kindsKey(account: AccountScope, id: String) = listKindsSettingKey(account.profileId, account.binding?.scope ?: "guest", id)
    private fun MediaDatabase.Transaction.readList(row: LocalEntity): SourceList {
        val setting = entity(LocalCollection.LOCAL_SETTING, kindsKey(accountScope(), row.key))
        val kinds = setting?.value?.getValue("value")?.jsonArray?.map { MediaKind.valueOf(it.jsonPrimitive.content) }?.toSet()
        return list(row, kinds)
    }
    private fun MediaDatabase.Transaction.writeKinds(id: String, kinds: Set<MediaKind>?) {
        val key = kindsKey(accountScope(), id)
        if (kinds == null) remove(LocalCollection.LOCAL_SETTING, key)
        else put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject {
            put("key", key); put("value", JsonArray(kinds.sortedBy { it.ordinal }.map { JsonPrimitive(it.name) }))
        }))
    }
    private fun name(raw: String) = requireNotNull(normalizedListName(raw)).also {
        require(it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it))
    }
    private fun MediaDatabase.Transaction.requireList(id: String): LocalEntity {
        validateLocalId(id)
        return checkNotNull(entity(LocalCollection.LIST, id)) { "This list is no longer available" }
    }
    private fun MediaDatabase.Transaction.allRows(parent: String? = null): List<LocalEntity> {
        return editableListRows(parent)
    }
    private fun MediaDatabase.Transaction.update(row: LocalEntity, patch: JsonObject) {
        val next = JsonObject(row.value + patch)
        if (next != row.value) put(LocalEntity(row.collection, JsonObject(next + ("updatedAt" to JsonPrimitive(System.currentTimeMillis())))))
    }
    private fun MediaDatabase.Transaction.linkedLegacyList(row: LocalEntity): CustomList? {
        if (!migrationComplete(LEGACY_RICH_MIGRATION) || !hasLegacyListAlias(row.key)) return null
        return legacyLibraryState().customLists.single { listKey(it.name) == listKey(list(row).name) }
    }
    suspend fun page(account: AccountScope, offset: Int = 0, limit: Int = 100): List<SourceList> = database.transaction(account.profileId) {
        requireAccountScope(account); orderedLists(limit = limit, offset = offset).map { readList(it) }
    }
    suspend fun get(account: AccountScope, id: String): SourceList? = database.transaction(account.profileId) {
        requireAccountScope(account); validateLocalId(id); entity(LocalCollection.LIST, id)?.let { readList(it) }
    }
    suspend fun members(account: AccountScope, id: String, offset: Int = 0, limit: Int = 100): List<MediaRef> = database.transaction(account.profileId) {
        requireAccountScope(account); requireList(id); orderedLists(id, limit, offset).map { requireNotNull(it.ref) }
    }
    suspend fun count(account: AccountScope, id: String): Long = database.transaction(account.profileId) {
        requireAccountScope(account); requireList(id); listMemberCount(id)
    }
    suspend fun listsOf(account: AccountScope, ref: MediaRef): Set<String> = database.transaction(account.profileId) {
        requireAccountScope(account); listsContaining(ref).map { requireNotNull(it.parentId) }.toSet()
    }
    suspend fun create(account: AccountScope, rawName: String, member: MediaRef? = null, kinds: Set<MediaKind>? = null): SourceList = database.transaction(account.profileId) {
        requireAccountScope(account)
        val name = name(rawName); val rows = allRows()
        check(rows.size < 20_000)
        require(rows.none { listKey(list(it).name) == listKey(name) }) { "A list already has this name" }
        val now = System.currentTimeMillis()
        val row = LocalEntity(LocalCollection.LIST, buildJsonObject {
            put("id", UUID.randomUUID().toString()); put("name", name)
            put("position", (rows.lastOrNull()?.let { list(it) }?.position ?: -1) + 1); put("createdAt", now); put("updatedAt", now)
        })
        put(row)
        writeKinds(row.key, kinds)
        member?.let { setMembership(row.key, it, true) }
        readList(row)
    }
    suspend fun rename(account: AccountScope, id: String, rawName: String) = database.transaction(account.profileId) {
        requireAccountScope(account)
        val row = requireList(id); val name = name(rawName)
        require(allRows().none { it.key != id && listKey(list(it).name) == listKey(name) }) { "A list already has this name" }
        val linked = linkedLegacyList(row)
        if (linked != null) check(renameLegacyList(account, linked.name, name) != null) { "This list could not be renamed" }
        else update(row, buildJsonObject { put("name", name) })
        Unit
    }
    suspend fun delete(account: AccountScope, id: String) = database.transaction(account.profileId) {
        requireAccountScope(account); validateLocalId(id)
        val row = entity(LocalCollection.LIST, id) ?: return@transaction false
        val linked = linkedLegacyList(row)
        if (linked != null) deleteLegacyList(account, linked.name) else remove(LocalCollection.LIST, id)
    }
    suspend fun setMember(account: AccountScope, id: String, ref: MediaRef, member: Boolean,
        keepEmptyMalList: Boolean = AccountService.active == AccountService.MAL) = database.transaction(account.profileId) {
        requireAccountScope(account); setMembership(id, ref, member, keepEmptyMalList)
    }
    private fun MediaDatabase.Transaction.setMembership(id: String, ref: MediaRef, member: Boolean, keepEmptyMalList: Boolean = false) {
        val parent = requireList(id)
        val key = "$id:${ref.kind}:${ref.mediaKey}"
        val previous = entity(LocalCollection.LIST_MEMBER, key)
        val animeId = ref.anilistAnimeIdOrNull()
        val linked = if (animeId != null) linkedLegacyList(parent) else null
        if (linked != null) {
            if ((previous != null) == member) return
            val metadata = checkNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")) { "Save or open this title before adding it to a list" }
            val entry = linked.entries.firstOrNull { it.anilistId == animeId } ?: WatchlistEntry(requireNotNull(animeId),
                metadata.value.getValue("title").jsonPrimitive.content, metadata.value["poster"]?.jsonPrimitive?.contentOrNull, metadata.ref?.format)
            setLegacyListMember(accountScope(), linked.name, entry, member, keepEmptyMalList)
            return
        }
        if (!member) remove(LocalCollection.LIST_MEMBER, key)
        else if (previous == null) {
            checkNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")) { "Save or open this title before adding it to a list" }
            val rows = allRows(id); check(rows.size < 20_000)
            val now = System.currentTimeMillis()
            put(LocalEntity(LocalCollection.LIST_MEMBER, buildJsonObject {
                put("parentId", id); put("ref", storageJson.encodeToJsonElement(ref))
                put("position", (rows.lastOrNull()?.value?.get("position")?.jsonPrimitive?.longOrNull ?: -1) + 1)
                put("addedAt", now); put("updatedAt", now)
            }))
        }
        Unit
    }
    suspend fun reorder(account: AccountScope, orderedIds: List<String>) = database.transaction(account.profileId) {
        requireAccountScope(account)
        require(orderedIds.size <= 20_000 && orderedIds.distinct().size == orderedIds.size)
        orderedIds.forEach(::validateLocalId)
        val remaining = allRows().associateByTo(linkedMapOf()) { it.key }
        val ordered = orderedIds.mapNotNull { remaining.remove(it) } + remaining.values
        ordered.forEachIndexed { index, row -> update(row, buildJsonObject { put("position", index) }) }
    }
    suspend fun move(account: AccountScope, id: String, toIndex: Int) = database.transaction(account.profileId) {
        requireAccountScope(account); validateLocalId(id)
        val rows = allRows().toMutableList(); val from = rows.indexOfFirst { it.key == id }
        if (from < 0) return@transaction
        rows.add(toIndex.coerceIn(0, rows.lastIndex), rows.removeAt(from))
        rows.forEachIndexed { index, row -> update(row, buildJsonObject { put("position", index) }) }
    }
}
