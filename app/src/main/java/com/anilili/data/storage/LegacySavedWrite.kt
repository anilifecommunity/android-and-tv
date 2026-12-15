package com.anilili.data.storage

import com.anilili.data.library.WatchlistEntry
import com.anilili.data.library.mergeWatchlistEntries
import com.anilili.data.model.legacyAndroidAnimeRef
import kotlinx.serialization.json.*

private fun MediaDatabase.Transaction.queueSavedIds(ids: Collection<Int>, pending: List<Int>): Boolean {
    require(ids.none { it == 0 })
    val queued = pending.toHashSet()
    val fresh = ids.distinct().filter { it > 0 && it !in queued }
    if (fresh.isEmpty()) return false
    var position = pending.lastOrNull()?.let {
        requireNotNull(entity(LocalCollection.ANIME_LOCAL, "pending:$it")).value.getValue("position").jsonPrimitive.int
    } ?: -1
    fresh.forEach { id ->
        check(position < Int.MAX_VALUE) { "Local saved delivery order is full" }
        put(legacyLocalRow("pending", id) { put("position", ++position) })
    }
    return true
}

/** Await before bulk/retry tracker requests; removals may have no remaining local title. */
internal fun MediaDatabase.Transaction.queueLegacySavedDelivery(account: AccountScope, ids: Collection<Int>): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    return queueSavedIds(ids, legacyLibraryState().pendingSavedSync)
}

private fun MediaDatabase.Transaction.removeSaved(id: Int, now: Long) {
    val ref = legacyAndroidAnimeRef(id)
    val library = requireNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}"))
    remove(LocalCollection.ANIME_LOCAL, "saved:$id")
    put(LocalEntity(library.collection, JsonObject(library.value - "savedAt" + ("updatedAt" to JsonPrimitive(now)))))
}

private fun MediaDatabase.Transaction.writeSaved(entry: WatchlistEntry, position: Int, now: Long) {
    val ref = legacyAndroidAnimeRef(entry.anilistId)
    val previous = entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")?.value.orEmpty()
    val card = entity(LocalCollection.ANIME_LOCAL, "saved:${entry.anilistId}")?.value
    val title = JsonPrimitive(entry.title)
    val poster = entry.cover?.let(::JsonPrimitive) ?: JsonNull
    val value = JsonObject(previous + buildJsonObject {
        put("ref", previous["ref"] ?: storageJson.encodeToJsonElement(ref))
        // Unchanged card text must not replace newer canonical metadata from another owner.
        if (card?.get("title") != title || "title" !in previous) put("title", title)
        if (card?.get("poster") != poster || "poster" !in previous) put("poster", poster)
        put("savedAt", entry.addedAt)
    })
    if (value != previous) put(LocalEntity(LocalCollection.LIBRARY, JsonObject(value + ("updatedAt" to JsonPrimitive(now)))))
    put(legacyLocalRow("saved", entry.anilistId) {
        put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
        put("format", entry.format?.let(::JsonPrimitive) ?: JsonNull); put("averageScore", entry.averageScore?.let(::JsonPrimitive) ?: JsonNull)
        put("position", position)
    })
}

/** Queue delivery before returning; external work follows the successful commit. */
internal fun MediaDatabase.Transaction.changeLegacySaves(
    account: AccountScope, additions: List<WatchlistEntry>, removals: Set<Int>, queueDelivery: Boolean,
): Set<Int> {
    requireLocalMutation(); requireAccountScope(account)
    require(additions.none { it.anilistId in removals })
    val state = legacyLibraryState()
    val existingIds = state.watchlist.map { it.anilistId }.toSet()
    val added = additions.distinctBy { it.anilistId }.filter { it.anilistId !in existingIds }
    val removed = removals.intersect(existingIds)
    val changed = added.map { it.anilistId }.toSet() + removed
    if (changed.isEmpty()) return emptySet()
    val now = System.currentTimeMillis()
    removed.forEach { removeSaved(it, now) }
    added.forEachIndexed { position, entry -> writeSaved(entry.copy(addedAt = now), position, now) }
    val ordered = added + state.watchlist.filter { it.anilistId !in removed }
    for ((position, entry) in ordered.withIndex()) {
        val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "saved:${entry.anilistId}"))
        put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(position)))))
    }
    if (queueDelivery) queueSavedIds(changed, state.pendingSavedSync)
    return changed
}

/** Account refresh reuses merge policy and never queues a change back to that tracker. */
internal fun MediaDatabase.Transaction.hydrateLegacySaves(account: AccountScope, entries: List<WatchlistEntry>,
    knownRemoteIds: Set<Int>, previousRemoteIds: Set<Int>): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    require(entries.all { it.anilistId > 0 } && knownRemoteIds.all { it > 0 } && previousRemoteIds.all { it > 0 })
    val state = legacyLibraryState(); val now = System.currentTimeMillis()
    val pending = state.pendingSavedSync.toSet()
    val savedIds = state.watchlist.mapTo(mutableSetOf()) { it.anilistId }
    // An in-flight read cannot undo a choice still waiting for its authenticated acknowledgment.
    val eligible = entries.filterNot { it.anilistId in pending && it.anilistId !in savedIds }
    val merged = mergeWatchlistEntries(state.watchlist, eligible, knownRemoteIds, previousRemoteIds - pending, addedAt = now)
    if (merged == state.watchlist) return false
    val retained = merged.map { it.anilistId }.toSet()
    state.watchlist.filter { it.anilistId !in retained }.forEach { removeSaved(it.anilistId, now) }
    merged.forEachIndexed { position, entry -> writeSaved(entry, position, now) }
    return true
}

/** A late acknowledgment cannot settle the opposite current saved choice. */
internal fun MediaDatabase.Transaction.settleLegacySaves(account: AccountScope, delivered: Map<Int, Boolean>): Set<Int> {
    requireLocalMutation(); requireAccountScope(account)
    require(delivered.keys.all { it > 0 })
    val state = legacyLibraryState()
    val saved = state.watchlist.map { it.anilistId }.toSet()
    val settled = state.pendingSavedSync.filter { id -> delivered[id] == (id in saved) }.toSet()
    settled.forEach { remove(LocalCollection.ANIME_LOCAL, "pending:$it") }
    return settled
}
