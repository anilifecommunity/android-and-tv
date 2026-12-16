package com.anilili.data.backup

import com.anilili.data.library.listKey
import com.anilili.data.library.LibraryStore
import com.anilili.data.model.MediaTarget
import com.anilili.data.storage.*
import kotlinx.serialization.json.*

enum class BackupTitlePolicy { KEEP_DEVICE, USE_BACKUP }

/** Preview contains counts and user-visible rename decisions, never private source access or account IDs. */
data class MediaRestorePreview(val newTitles: Int, val existingTitles: Int, val changedRows: Int,
    val sourceTitles: Int, val renamedLists: List<String>)

internal class PreparedMediaRestore internal constructor(
    internal val account: AccountScope, internal val revision: Long, val preview: MediaRestorePreview,
    internal val removals: Set<Pair<LocalCollection, String>>, internal val upserts: List<LocalEntity>,
    internal val adoptedTitles: Set<MediaTarget>,
    internal val savedChoices: Set<Int>,
    internal val listChoices: List<Pair<String, Int>>, internal val createdLists: Set<String>,
) {
    override fun toString() = "PreparedMediaRestore"
}

private val titleCollections = setOf(LocalCollection.LIBRARY, LocalCollection.PROGRESS, LocalCollection.READING_POSITION)
private val titleRoles = setOf("saved", "watched", "history", "unit")
private fun LocalEntity.titleTarget(): MediaTarget? = ref?.target?.takeIf {
    collection in titleCollections || collection == LocalCollection.ANIME_LOCAL && value["role"]?.jsonPrimitive?.content in titleRoles
}
private fun LocalEntity.identity() = collection to key

/** Preview and apply use the same deterministic plan; title clocks/flags are one conflict unit. */
internal fun MediaDatabase.Transaction.prepareMediaRestore(account: AccountScope, incoming: PreparedMediaBackup,
    policy: BackupTitlePolicy): PreparedMediaRestore {
    requireLocalMutation(); requireAccountScope(account)
    val current = exportMediaBackup(account).prepare()
    val old = current.rows.associateBy { it.identity() }
    val desired = old.toMutableMap()
    val existingTitles = current.rows.mapNotNull { it.titleTarget() }.toSet()
    val incomingTitles = incoming.rows.mapNotNull { it.titleTarget() }.toSet()
    val adopt = if (policy == BackupTitlePolicy.USE_BACKUP) incomingTitles else incomingTitles - existingTitles
    // Adopting backup title state replaces its complete clocks/flags, not one row from each device.
    desired.entries.removeAll { (_, row) -> row.titleTarget() in adopt }

    val parentNames = mutableMapOf<String, String>()
    val renamed = mutableListOf<String>()
    for (collection in listOf(LocalCollection.LIST, LocalCollection.GROUP)) {
        val names = current.rows.filter { it.collection == collection }.mapTo(mutableSetOf()) { listKey(it.value.getValue("name").jsonPrimitive.content) }
        for (row in incoming.rows.filter { it.collection == collection }) {
            val existing = old[row.identity()]
            var chosen = existing?.value?.getValue("name")?.jsonPrimitive?.content ?: row.value.getValue("name").jsonPrimitive.content
            if (existing == null && listKey(chosen) in names) {
                val original = chosen
                var suffix = 1
                do {
                    check(suffix <= 20_000) { "Too many conflicting list names" }
                    chosen = original.take(980) + " (restored ${suffix++})"
                } while (listKey(chosen) in names)
                renamed += chosen
            }
            names += listKey(chosen)
            if (collection == LocalCollection.LIST) parentNames[row.key] = chosen
            if (existing == null) desired[row.identity()] = LocalEntity(collection, JsonObject(row.value + ("name" to JsonPrimitive(chosen))))
        }
    }
    val existingAliases = current.rows.filter { it.collection == LocalCollection.ANIME_LOCAL && it.value["role"] == JsonPrimitive("list-alias") }
        .mapTo(mutableSetOf()) { it.parentId }
    for (row in incoming.rows) {
        if (row.collection in setOf(LocalCollection.LIST, LocalCollection.GROUP)) continue
        val target = row.titleTarget()
        if (target != null) {
            if (target in adopt) desired[row.identity()] = row
            continue
        }
        if (row.collection == LocalCollection.ANIME_LOCAL && row.value["role"] == JsonPrimitive("list-alias")) {
            if (row.parentId in existingAliases) continue
            val alias = LocalEntity(row.collection, JsonObject(row.value + ("name" to JsonPrimitive(parentNames.getValue(requireNotNull(row.parentId))))))
            require(desired[alias.identity()] == null) { "Conflicting linked list names" }
            desired[alias.identity()] = alias
        } else if (row.collection == LocalCollection.ANIME_LOCAL && row.value["role"] == JsonPrimitive("activity")) {
            val previous = old[row.identity()]
            if (previous == null || row.value.getValue("count").jsonPrimitive.int > previous.value.getValue("count").jsonPrimitive.int) desired[row.identity()] = row
        } else if (old[row.identity()] == null) {
            desired[row.identity()] = row
        }
    }
    val mergedKinds = current.listKinds.associateByTo(linkedMapOf()) { it.listId }
    incoming.listKinds.forEach { if (it.listId !in mergedKinds) mergedKinds[it.listId] = it }
    val continueRows = desired.values.filter { it.collection == LocalCollection.ANIME_LOCAL && it.value["role"] == JsonPrimitive("history") }
        .sortedWith(compareByDescending<LocalEntity> { it.value.getValue("updatedAt").jsonPrimitive.long }.thenBy { it.key })
    // Cap the visible rail without deleting any exact unit clock or explicit watched/unread flag.
    continueRows.drop(LibraryStore.MAX_HISTORY).forEach { desired.remove(it.identity()) }
    val merged = MediaBackup(desired.values.map { BackupMediaRow(it.collection.name, it.value) }, mergedKinds.values.toList()).prepare()
    val upserts = merged.rows.filter { old[it.identity()] != it }.toMutableList()
    val removals = (old.keys - desired.keys).toMutableSet()
    // Remote-seeded Continue rows are intentionally absent from export. They cannot survive removal
    // of the typed title state they point at when the user explicitly adopts that title's backup.
    for (role in titleRoles) {
        var after: String? = null
        while (true) {
            val page = animeLocalRoleRows(role, after)
            for (row in page) if (row.ref?.target in adopt && row.identity() !in desired) removals += row.identity()
            if (page.size < 1000) break
            after = page.last().key
        }
    }
    for (control in merged.listKinds) {
        val key = listKindsSettingKey(account.profileId, account.binding?.scope ?: "guest", control.listId)
        val row = LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject {
            put("key", key); put("value", JsonArray(control.kinds.map { JsonPrimitive(it.name) }))
        })
        if (entity(row.collection, row.key) != row) upserts += row
    }
    // Parents precede children regardless of the order of rows in an imported JSON file.
    return PreparedMediaRestore(account, revision + if (changed) 1 else 0,
        MediaRestorePreview((incomingTitles - existingTitles).size, incomingTitles.intersect(existingTitles).size,
            removals.size + upserts.size, incoming.sourceTitles.size, renamed.toList()),
        removals.toSet(), upserts.sortedBy { it.collection.ordinal }, adopt,
        adopt.mapNotNull { target ->
            val key = LocalCollection.LIBRARY to "${target.kind}:${target.mediaKey}"
            if (old[key]?.value?.get("savedAt")?.jsonPrimitive?.longOrNull == null &&
                desired[key]?.value?.get("savedAt")?.jsonPrimitive?.longOrNull == null) null
            else (desired[key] ?: old[key])?.ref?.legacyFacadeIdOrNull()?.takeIf { it > 0 }
        }.toSet(),
        desired.values.filter { it.collection == LocalCollection.LIST_MEMBER &&
            (it.ref?.target in adopt || old[it.identity()] != it) }.mapNotNull { row ->
            row.ref?.legacyFacadeIdOrNull()?.takeIf { it > 0 }?.let { requireNotNull(row.parentId) to it }
        }, upserts.filter { it.collection == LocalCollection.LIST }.mapTo(mutableSetOf()) { it.key })
}

/** All media, list/filter controls and the ordinary outbox commit or roll back together. */
internal fun MediaDatabase.Transaction.applyMediaRestore(plan: PreparedMediaRestore): Int {
    requireLocalMutation(); requireAccountScope(plan.account)
    check(revision == plan.revision) { "The library changed after the backup preview. Review it again before restoring." }
    cancelRestoredTrackerChoices(plan)
    adoptPhysicalProgress(plan.adoptedTitles)
    var changed = 0
    for ((collection, key) in plan.removals) if (remove(collection, key)) changed++
    for (row in plan.upserts) if (put(row)) changed++
    return changed
}
