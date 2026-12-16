package com.anilili.data.library

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.model.MediaRef
import com.anilili.data.storage.*
import java.util.UUID
import kotlinx.serialization.json.*

internal class SourceGroup(val id: String, val name: String, val position: Long, val coverMode: String, val coverAssetId: String?)
internal fun sourceGroupCoverId(ref: MediaRef) = "entry-" + extensionSha256("${ref.kind}:${ref.mediaKey}".toByteArray(Charsets.UTF_8))

/** Native adaptation of the pinned predecessor series groups; see extensions/PREDECESSOR.json. */
internal class SourceGroupStore(private val database: MediaDatabase) {
    private fun group(row: LocalEntity) = SourceGroup(row.key, row.value.getValue("name").jsonPrimitive.content,
        row.value["position"]?.jsonPrimitive?.longOrNull ?: 0, row.value["coverMode"]?.jsonPrimitive?.contentOrNull ?: "auto",
        row.value["coverAssetId"]?.jsonPrimitive?.contentOrNull)
    private fun memberKey(id: String, ref: MediaRef) = "$id:${ref.kind}:${ref.mediaKey}"
    private fun name(raw: String): String = requireNotNull(normalizedListName(raw)).also {
        require(it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it))
    }
    private fun MediaDatabase.Transaction.requireGroup(id: String): LocalEntity {
        validateLocalId(id)
        return checkNotNull(entity(LocalCollection.GROUP, id)) { "This group is no longer available" }
    }

    private fun MediaDatabase.Transaction.update(row: LocalEntity, patch: JsonObject) {
        val next = JsonObject(row.value + patch)
        if (next != row.value) put(LocalEntity(row.collection, JsonObject(next + ("updatedAt" to JsonPrimitive(System.currentTimeMillis())))))
    }

    private fun MediaDatabase.Transaction.allRows(parent: String? = null): MutableList<LocalEntity> {
        val result = mutableListOf<LocalEntity>()
        var bytes = 0L
        // shortcut: order edits load at most 20,000 rows/8 MiB; larger collections need sparse ranks.
        while (true) {
            val page = orderedGroups(parent, minOf(1000, 20_001 - result.size), result.size)
            check(result.size + page.size <= 20_000) { "This group is too large to reorder" }
            bytes += page.sumOf { it.value.toString().toByteArray(Charsets.UTF_8).size.toLong() }
            check(bytes <= 8L * 1024 * 1024) { "This group is too large to reorder" }
            result += page
            if (page.isEmpty()) return result
        }
    }

    suspend fun page(account: AccountScope, offset: Int = 0, limit: Int = 100): List<SourceGroup> = database.transaction(account.profileId) {
        requireAccountScope(account)
        orderedGroups(limit = limit, offset = offset).map(::group)
    }
    suspend fun get(account: AccountScope, id: String): SourceGroup? = database.transaction(account.profileId) {
        requireAccountScope(account); validateLocalId(id)
        entity(LocalCollection.GROUP, id)?.let(::group)
    }
    suspend fun members(account: AccountScope, id: String, offset: Int = 0, limit: Int = 100): List<MediaRef> = database.transaction(account.profileId) {
        requireAccountScope(account); requireGroup(id)
        orderedGroups(id, limit, offset).map { requireNotNull(it.ref) }
    }
    suspend fun groupsOf(account: AccountScope, ref: MediaRef): Set<String> = database.transaction(account.profileId) {
        requireAccountScope(account)
        groupsContaining(ref).mapTo(linkedSetOf()) { requireNotNull(it.parentId) }
    }
    suspend fun coverMember(account: AccountScope, id: String, hideAdult: Boolean): MediaRef? = database.transaction(account.profileId) {
        requireAccountScope(account)
        val group = group(requireGroup(id))
        var offset = 0
        var fallback: MediaRef? = null
        while (offset < 20_000) {
            val rows = orderedGroups(id, 100, offset)
            for (row in rows) {
                val ref = requireNotNull(row.ref)
                val metadata = entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}") ?: continue
                val allowed = !hideAdult || metadata.value["isAdult"]?.jsonPrimitive?.booleanOrNull == false
                if (allowed && fallback == null) fallback = ref
                if (group.coverMode != "entry" && allowed) return@transaction ref
                if (group.coverMode == "entry" && sourceGroupCoverId(ref) == group.coverAssetId) return@transaction ref.takeIf { allowed }
            }
            if (rows.size < 100) return@transaction fallback
            offset += rows.size
        }
        fallback
    }

    suspend fun create(account: AccountScope, rawName: String, member: MediaRef? = null): SourceGroup = database.transaction(account.profileId) {
        requireAccountScope(account)
        val name = name(rawName)
        val groups = allRows()
        check(groups.size < 20_000) { "This collection has too many groups to edit" }
        require(groups.none { listKey(it.value.getValue("name").jsonPrimitive.content) == listKey(name) }) { "A group already has this name" }
        val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        val row = LocalEntity(LocalCollection.GROUP, buildJsonObject {
            put("id", id); put("name", name); put("position", (groups.lastOrNull()?.let(::group)?.position ?: -1) + 1)
            put("coverMode", "auto"); put("createdAt", now); put("updatedAt", now)
        })
        put(row)
        member?.let { addMember(id, it) }
        group(row)
    }
    suspend fun rename(account: AccountScope, id: String, rawName: String) = database.transaction(account.profileId) {
        requireAccountScope(account)
        val row = requireGroup(id); val name = name(rawName)
        require(allRows().none { it.key != id && listKey(it.value.getValue("name").jsonPrimitive.content) == listKey(name) }) { "A group already has this name" }
        update(row, buildJsonObject { put("name", name) })
    }
    suspend fun delete(account: AccountScope, id: String) = database.transaction(account.profileId) {
        requireAccountScope(account); validateLocalId(id)
        remove(LocalCollection.GROUP, id)
    }

    private fun MediaDatabase.Transaction.removeMember(row: LocalEntity) {
        val parent = requireGroup(requireNotNull(row.parentId))
        remove(LocalCollection.GROUP_MEMBER, row.key)
        if (parent.value["coverAssetId"]?.jsonPrimitive?.contentOrNull == sourceGroupCoverId(requireNotNull(row.ref)))
            update(parent, buildJsonObject { put("coverMode", "auto"); put("coverAssetId", JsonNull) })
    }
    suspend fun add(account: AccountScope, id: String, ref: MediaRef) = database.transaction(account.profileId) {
        requireAccountScope(account)
        addMember(id, ref)
    }
    private fun MediaDatabase.Transaction.addMember(id: String, ref: MediaRef) {
        requireGroup(id)
        checkNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")) { "Save or open this title before grouping it" }
        val previous = groupsContaining(ref)
        previous.filter { it.parentId != id }.forEach { removeMember(it) }
        if (previous.none { it.parentId == id }) {
            val rows = allRows(id)
            check(rows.size < 20_000) { "This group has too many members to edit" }
            val now = System.currentTimeMillis()
            put(LocalEntity(LocalCollection.GROUP_MEMBER, buildJsonObject {
                put("parentId", id); put("ref", storageJson.encodeToJsonElement(ref))
                put("position", (rows.lastOrNull()?.value?.get("position")?.jsonPrimitive?.longOrNull ?: -1) + 1)
                put("addedAt", now); put("updatedAt", now)
            }))
        }
        Unit
    }
    suspend fun remove(account: AccountScope, id: String, ref: MediaRef) = database.transaction(account.profileId) {
        requireAccountScope(account); requireGroup(id)
        entity(LocalCollection.GROUP_MEMBER, memberKey(id, ref))?.let { removeMember(it) }
        Unit
    }
    suspend fun ungroup(account: AccountScope, ref: MediaRef) = database.transaction(account.profileId) {
        requireAccountScope(account)
        groupsContaining(ref).forEach { removeMember(it) }
    }

    private fun MediaDatabase.Transaction.move(rows: MutableList<LocalEntity>, key: String, toIndex: Int) {
        val from = rows.indexOfFirst { it.key == key }
        if (from < 0) return
        rows.add(toIndex.coerceIn(0, rows.lastIndex), rows.removeAt(from))
        rows.forEachIndexed { index, row ->
            if (row.value["position"]?.jsonPrimitive?.longOrNull != index.toLong()) update(row, buildJsonObject { put("position", index) })
        }
    }
    suspend fun moveMember(account: AccountScope, id: String, ref: MediaRef, toIndex: Int) = database.transaction(account.profileId) {
        requireAccountScope(account); requireGroup(id)
        move(allRows(id), memberKey(id, ref), toIndex)
    }
    suspend fun moveGroup(account: AccountScope, id: String, toIndex: Int) = database.transaction(account.profileId) {
        requireAccountScope(account); requireGroup(id)
        move(allRows(), id, toIndex)
    }
    suspend fun cover(account: AccountScope, id: String, ref: MediaRef?) = database.transaction(account.profileId) {
        requireAccountScope(account)
        val row = requireGroup(id)
        if (ref != null) checkNotNull(entity(LocalCollection.GROUP_MEMBER, memberKey(id, ref))) { "Choose a member of this group" }
        update(row, buildJsonObject { put("coverMode", if (ref == null) "auto" else "entry"); put("coverAssetId", ref?.let(::sourceGroupCoverId)?.let(::JsonPrimitive) ?: JsonNull) })
    }
    suspend fun purgeTitle(account: AccountScope, ref: MediaRef) = database.transaction(account.profileId) {
        requireAccountScope(account)
        for (member in groupsContaining(ref)) {
            removeMember(member)
            val id = requireNotNull(member.parentId)
            if (orderedGroups(id, 1).isEmpty()) remove(LocalCollection.GROUP, id)
        }
    }
}
