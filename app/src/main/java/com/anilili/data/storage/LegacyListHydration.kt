package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.remote.isCatalogueNativeMediaId
import java.util.UUID
import kotlinx.serialization.json.*

/** The caller supplies its filtered tracker snapshot; delivery and transient tags remain there. */
internal fun MediaDatabase.Transaction.hydrateLegacyLists(account: AccountScope, remoteNames: List<String>,
    remoteMembers: Map<String, List<WatchlistEntry>>): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    remoteNames.forEach { name ->
        require(name.isNotBlank() && name.length <= 1024 && name.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(name))
    }
    remoteMembers.forEach { (key, entries) ->
        require(key.isNotBlank() && key.length <= 1024 && key == listKey(key))
        entries.forEach { entry ->
            require(entry.anilistId > 0 && entry.addedAt in 0..MAX_JSON_INTEGER)
            legacyMemberAnnotation("validation", entry)
        }
    }
    val parents = editableListRows()
    val byName = parents.associateByTo(linkedMapOf()) { listKey(it.value.getValue("name").jsonPrimitive.content) }
    check(byName.size == parents.size) { "Duplicate local list names" }
    val merged = mergedCustomLists(state.customLists, remoteNames, remoteMembers, state.customListOps, ::isCatalogueNativeMediaId)
    val linked = state.customLists.mapTo(mutableSetOf()) { listKey(it.name) }
    check(merged.none { listKey(it.name) in byName && listKey(it.name) !in linked }) { "Remote list conflicts with a local category" }
    val aliases = buildList {
        var after: String? = null
        while (true) {
            val page = animeLocalRows(after)
            addAll(page.filter { it.value["role"] == JsonPrimitive("list-alias") })
            if (page.size < 1000) break
            after = page.last().key
        }
    }
    var position = maxOf(parents.maxOfOrNull { it.value["position"]?.jsonPrimitive?.longOrNull ?: 0 } ?: 0,
        aliases.maxOfOrNull { it.value.getValue("position").jsonPrimitive.long } ?: 0)
    var changed = false
    val now = System.currentTimeMillis()
    fun LocalEntity.managedAnime(): Boolean {
        val ref = requireNotNull(this.ref)
        val id = ref.anilistAnimeIdOrNull() ?: return false
        return ref.target == legacyAndroidAnimeRef(id).target
    }
    val retained = merged.mapTo(mutableSetOf()) { listKey(it.name) }
    for (missing in state.customLists.filter { listKey(it.name) !in retained }) {
        val parent = byName.getValue(listKey(missing.name))
        val members = editableListRows(parent.key)
        for (member in members.filter { it.managedAnime() }) {
            if (remove(member.collection, member.key)) changed = true
            if (remove(LocalCollection.ANIME_LOCAL, "member:${parent.key}:${requireNotNull(member.ref).anilistAnimeIdOrNull()}")) changed = true
        }
        // Reading/source-only members keep the same parent and its visibility/settings.
        if (members.all { it.managedAnime() }) {
            if (remove(parent.collection, parent.key)) changed = true
            byName.remove(listKey(missing.name))
        }
    }
    for (list in merged) {
        val nameKey = listKey(list.name)
        var parent = byName[nameKey]
        if (parent == null) {
            check(byName.size < 20_000 && position < MAX_JSON_INTEGER) { "Local list order is full" }
            val id = UUID.randomUUID().toString()
            parent = LocalEntity(LocalCollection.LIST, buildJsonObject {
                put("id", id); put("name", list.name); put("position", ++position); put("createdAt", list.createdAt); put("updatedAt", now)
            })
            if (put(parent)) changed = true
            if (put(legacyLocalRow("list-alias", parentId = id) { put("name", list.name); put("position", byName.size) })) changed = true
            byName[nameKey] = parent
        } else if (parent.value.getValue("name") != JsonPrimitive(list.name)) {
            if (put(LocalEntity(parent.collection, JsonObject(parent.value + buildJsonObject { put("name", list.name); put("updatedAt", now) })))) changed = true
        }
        val current = requireNotNull(parent)
        val old = editableListRows(current.key)
        val desired = list.entries.mapTo(mutableSetOf()) { legacyAndroidAnimeRef(it.anilistId).target }
        for (member in old.filter { it.managedAnime() && it.ref!!.target !in desired }) {
            if (remove(member.collection, member.key)) changed = true
            if (remove(LocalCollection.ANIME_LOCAL, "member:${current.key}:${member.ref!!.anilistAnimeIdOrNull()}")) changed = true
        }
        val other = old.filter { !it.managedAnime() && it.ref!!.target !in desired }
        check(list.entries.size.toLong() + other.size <= 20_000) { "This list is too large to edit" }
        list.entries.forEachIndexed { index, entry -> if (writeLegacyListMember(current.key, entry, index, now)) changed = true }
        other.forEachIndexed { index, member ->
            val value = JsonObject(member.value + ("position" to JsonPrimitive(list.entries.size + index)))
            if (put(LocalEntity(member.collection, value))) changed = true
        }
    }
    return changed
}
