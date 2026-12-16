package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import java.util.UUID
import kotlinx.serialization.json.*

private fun legacyListName(raw: String): String? = normalizedListName(raw)?.takeIf {
    it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it)
}

private fun MediaDatabase.Transaction.legacyList(state: LegacyLibraryState, name: String): LocalEntity? {
    if (state.customLists.none { listKey(it.name) == listKey(name) }) return null
    return editableListRows().single { listKey(it.value.getValue("name").jsonPrimitive.content) == listKey(name) }
}

internal fun MediaDatabase.Transaction.writeListOps(previous: CustomListOps, next: CustomListOps) {
    val rows = legacyCustomListOpRows(next)
    val keys = rows.map { it.key }.toSet()
    legacyCustomListOpRows(previous).filter { it.key !in keys }.forEach { remove(it.collection, it.key) }
    rows.forEach { put(it) }
}

private fun MediaDatabase.Transaction.prependMembers(parent: LocalEntity, entries: List<WatchlistEntry>) {
    if (entries.isEmpty()) return
    require(entries.map { it.anilistId }.distinct().size == entries.size)
    val members = editableListRows(parent.key)
    check(members.size.toLong() + entries.size <= 20_000) { "This list is too large to edit" }
    val now = System.currentTimeMillis()
    members.forEachIndexed { index, row -> put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(index + entries.size))))) }
    entries.forEachIndexed { position, entry ->
        val ref = legacyAndroidAnimeRef(entry.anilistId); val key = "${ref.kind}:${ref.mediaKey}"
        check(entity(LocalCollection.LIST_MEMBER, "${parent.key}:$key") == null) { "Membership already exists" }
        writeLegacyListMember(parent.key, entry, position, now)
    }
}

internal fun legacyMemberAnnotation(parent: String, entry: WatchlistEntry) = legacyLocalRow("member", entry.anilistId, parent) {
    put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
    put("format", entry.format?.let(::JsonPrimitive) ?: JsonNull); put("averageScore", entry.averageScore?.let(::JsonPrimitive) ?: JsonNull)
}

internal fun MediaDatabase.Transaction.writeLegacyListMember(parent: String, entry: WatchlistEntry, position: Int, now: Long): Boolean {
    val ref = legacyAndroidAnimeRef(entry.anilistId); val key = "${ref.kind}:${ref.mediaKey}"
    val library = entity(LocalCollection.LIBRARY, key)
    var changed = false
    if (library == null) changed = put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
        put("ref", storageJson.encodeToJsonElement(ref)); put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
    }))
    val old = entity(LocalCollection.LIST_MEMBER, "$parent:$key")
    val value = JsonObject(old?.value.orEmpty() + buildJsonObject {
        put("parentId", parent); put("ref", old?.value?.getValue("ref") ?: library?.value?.getValue("ref") ?: storageJson.encodeToJsonElement(ref))
        put("position", position); put("addedAt", entry.addedAt)
    })
    if (old?.value?.minus("updatedAt") != value - "updatedAt") {
        if (put(LocalEntity(LocalCollection.LIST_MEMBER, JsonObject(value + ("updatedAt" to JsonPrimitive(now)))))) changed = true
    }
    if (put(legacyMemberAnnotation(parent, entry))) changed = true
    return changed
}

internal fun MediaDatabase.Transaction.createLegacyList(account: AccountScope, rawName: String): String? {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    val name = legacyListName(rawName) ?: return null
    val parents = editableListRows()
    if (parents.any { listKey(it.value.getValue("name").jsonPrimitive.content) == listKey(name) }) return null
    check(parents.size < 20_000) { "Too many lists" }
    val now = System.currentTimeMillis(); val id = UUID.randomUUID().toString()
    parents.forEachIndexed { index, row -> put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(index + 1))))) }
    put(LocalEntity(LocalCollection.LIST, buildJsonObject {
        put("id", id); put("name", name); put("position", 0); put("createdAt", now); put("updatedAt", now)
    }))
    put(legacyLocalRow("list-alias", parentId = id) { put("name", name); put("position", 0) })
    writeListOps(state.customListOps, state.customListOps.created(name))
    return name
}

internal fun MediaDatabase.Transaction.renameLegacyList(account: AccountScope, from: String, rawTo: String): String? {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState(); val parent = legacyList(state, from) ?: return null
    val to = legacyListName(rawTo) ?: return null
    val oldName = parent.value.getValue("name").jsonPrimitive.content
    if (to == oldName) return to
    if (editableListRows().any { it.key != parent.key && listKey(it.value.getValue("name").jsonPrimitive.content) == listKey(to) }) return null
    var ops = state.customListOps.deleted(oldName).created(to)
    state.customLists.single { listKey(it.name) == listKey(oldName) }.entries.filter { it.anilistId > 0 }.forEach { ops = ops.added(to, it.anilistId) }
    put(LocalEntity(parent.collection, JsonObject(parent.value + buildJsonObject { put("name", to); put("updatedAt", System.currentTimeMillis()) })))
    writeListOps(state.customListOps, ops)
    return to
}

internal fun MediaDatabase.Transaction.deleteLegacyList(account: AccountScope, name: String): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState(); val parent = legacyList(state, name) ?: return false
    remove(LocalCollection.LIST, parent.key)
    writeListOps(state.customListOps, state.customListOps.deleted(parent.value.getValue("name").jsonPrimitive.content))
    return true
}

internal fun MediaDatabase.Transaction.setLegacyListMember(account: AccountScope, name: String, entry: WatchlistEntry,
    member: Boolean, keepEmptyMalList: Boolean): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState(); val parent = legacyList(state, name) ?: return false
    val ref = legacyAndroidAnimeRef(entry.anilistId); val key = "${parent.key}:${ref.kind}:${ref.mediaKey}"
    if ((entity(LocalCollection.LIST_MEMBER, key) != null) == member) return false
    val canonicalName = parent.value.getValue("name").jsonPrimitive.content
    if (member) {
        prependMembers(parent, listOf(entry.copy(addedAt = System.currentTimeMillis())))
    } else {
        remove(LocalCollection.LIST_MEMBER, key); remove(LocalCollection.ANIME_LOCAL, "member:${parent.key}:${entry.anilistId}")
    }
    var ops = when {
        entry.anilistId <= 0 -> state.customListOps
        member -> state.customListOps.added(canonicalName, entry.anilistId)
        else -> state.customListOps.removed(canonicalName, entry.anilistId)
    }
    if (!member && keepEmptyMalList && state.customLists.single { listKey(it.name) == listKey(canonicalName) }.entries.all { it.anilistId == entry.anilistId }) {
        ops = ops.created(canonicalName)
    }
    writeListOps(state.customListOps, ops)
    return true
}

/** V1 names resolve only to their existing linked lists, never an unrelated generic category. */
internal fun MediaDatabase.Transaction.importLegacyLists(account: AccountScope, imported: List<CustomList>): Int {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    val parents = editableListRows()
    val byName = parents.associateByTo(linkedMapOf()) { listKey(it.value.getValue("name").jsonPrimitive.content) }
    check(byName.size == parents.size) { "Duplicate local list names" }
    val linkedNames = state.customLists.mapTo(mutableSetOf()) { listKey(it.name) }
    var position = parents.lastOrNull()?.value?.get("position")?.jsonPrimitive?.longOrNull ?: 0L
    // Legacy parents can retain alias-order gaps after other lists were deleted.
    var after: String? = null
    while (true) {
        val page = animeLocalRows(after)
        for (row in page) if (row.value["role"] == JsonPrimitive("list-alias")) {
            position = maxOf(position, row.value.getValue("position").jsonPrimitive.long)
        }
        if (page.size < 1000) break
        after = page.last().key
    }
    var ops = state.customListOps; var created = 0
    val now = System.currentTimeMillis()
    for (incoming in imported) {
        val name = requireNotNull(legacyListName(incoming.name)) { "Invalid imported list name" }; val nameKey = listKey(name)
        var parent = byName[nameKey]
        check(parent == null || nameKey in linkedNames) { "Imported list conflicts with a local category" }
        if (parent == null) {
            check(byName.size < 20_000 && position < MAX_JSON_INTEGER) { "Local list order is full" }
            val id = UUID.randomUUID().toString()
            parent = LocalEntity(LocalCollection.LIST, buildJsonObject {
                put("id", id); put("name", name); put("position", ++position)
                put("createdAt", incoming.createdAt.takeIf { it > 0 } ?: now); put("updatedAt", now)
            })
            put(parent)
            put(legacyLocalRow("list-alias", parentId = id) { put("name", name); put("position", byName.size) })
            byName[nameKey] = parent; linkedNames += nameKey; created++
            ops = ops.created(name)
        }
        val known = editableListRows(parent.key).map { requireNotNull(it.ref).target }.toSet()
        val fresh = incoming.entries.distinctBy { it.anilistId }.filter { legacyAndroidAnimeRef(it.anilistId).target !in known }
        prependMembers(parent, fresh)
        fresh.filter { it.anilistId > 0 }.forEach { ops = ops.added(name, it.anilistId) }
    }
    if (ops != state.customListOps) writeListOps(state.customListOps, ops)
    return created
}

internal fun MediaDatabase.Transaction.settleLegacyListOps(account: AccountScope, sent: CustomListOps, kept: CustomListOps): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val previous = legacyLibraryState().customListOps
    val next = previous.minus(sent, kept)
    if (next == previous) return false
    writeListOps(previous, next)
    return true
}

/** A confirmed whole-account deletion must not be recreated by an older pending list add. */
internal fun MediaDatabase.Transaction.forgetLegacyListTitle(account: AccountScope, anilistId: Int, keepEmptyMalList: Boolean) {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    val ref = legacyAndroidAnimeRef(anilistId)
    var next = state.customListOps.copy(
        adds = state.customListOps.adds.mapValues { (_, ids) -> ids - anilistId }.filterValues { it.isNotEmpty() },
        removes = state.customListOps.removes.mapValues { (_, ids) -> ids - anilistId }.filterValues { it.isNotEmpty() },
    )
    state.customLists.filter { list -> list.entries.any { it.anilistId == anilistId } }.forEach { list ->
        val parent = requireNotNull(legacyList(state, list.name))
        remove(LocalCollection.LIST_MEMBER, "${parent.key}:${ref.kind}:${ref.mediaKey}")
        remove(LocalCollection.ANIME_LOCAL, "member:${parent.key}:$anilistId")
        if (keepEmptyMalList && list.entries.size == 1) next = next.created(list.name)
    }
    writeListOps(state.customListOps, next)
}
