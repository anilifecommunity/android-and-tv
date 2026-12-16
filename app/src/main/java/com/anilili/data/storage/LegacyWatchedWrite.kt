package com.anilili.data.storage

import com.anilili.data.library.WatchedEntry
import com.anilili.data.model.legacyAndroidAnimeRef
import kotlinx.serialization.json.*

private fun MediaDatabase.Transaction.writeWatched(entry: WatchedEntry, position: Int) {
    val ref = legacyAndroidAnimeRef(entry.anilistId)
    val previous = entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")?.value.orEmpty()
    put(LocalEntity(LocalCollection.LIBRARY, JsonObject(previous + buildJsonObject {
        put("ref", previous["ref"] ?: storageJson.encodeToJsonElement(ref)); put("title", entry.title)
        put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull); put("watchedAt", entry.watchedAt)
        put("updatedAt", System.currentTimeMillis())
    })))
    put(legacyLocalRow("watched", entry.anilistId) {
        put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
        put("format", entry.format?.let(::JsonPrimitive) ?: JsonNull); put("averageScore", entry.averageScore?.let(::JsonPrimitive) ?: JsonNull)
        put("episodes", entry.episodes?.let(::JsonPrimitive) ?: JsonNull); put("position", position)
    })
}

private fun MediaDatabase.Transaction.removeWatched(id: Int) {
    val ref = legacyAndroidAnimeRef(id)
    val library = requireNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}"))
    remove(LocalCollection.ANIME_LOCAL, "watched:$id")
    put(LocalEntity(library.collection, JsonObject(library.value - "watchedAt" + ("updatedAt" to JsonPrimitive(System.currentTimeMillis())))))
}

/** Manual title/episode controls; automatic completion and activity stay in completeLegacyEpisode. */
internal fun MediaDatabase.Transaction.editLegacyWatched(account: AccountScope, entry: WatchedEntry, watched: Boolean,
    removeContinue: Boolean, queueSavedDelivery: Boolean): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    if (state.watched.any { it.anilistId == entry.anilistId } == watched) return false
    if (!watched) { removeWatched(entry.anilistId); return true }
    writeWatched(entry.copy(watchedAt = System.currentTimeMillis()), 0)
    state.watched.forEachIndexed { index, old ->
        val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "watched:${old.anilistId}"))
        put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(index + 1)))))
    }
    changeLegacySaves(account, emptyList(), setOf(entry.anilistId), queueSavedDelivery)
    if (removeContinue) removeLegacyHistory(account, setOf(entry.anilistId))
    return true
}

/** Backup merge adds marks without applying the destructive side effects of a manual title mark. */
internal fun MediaDatabase.Transaction.importLegacyWatched(account: AccountScope, entries: List<WatchedEntry>): Int {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    val known = state.watched.map { it.anilistId }.toSet()
    val fresh = entries.distinctBy { it.anilistId }.filter { it.anilistId !in known }
    if (fresh.isEmpty()) return 0
    state.watched.forEachIndexed { index, old ->
        val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "watched:${old.anilistId}"))
        put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(index)))))
    }
    fresh.forEachIndexed { index, entry -> writeWatched(entry, state.watched.size + index) }
    return fresh.size
}

/** Provider success about an older mark cannot erase a newer local replacement. */
internal fun MediaDatabase.Transaction.settleLegacyWatched(account: AccountScope, delivered: List<WatchedEntry>): Set<Int> {
    requireLocalMutation(); requireAccountScope(account)
    require(delivered.map { it.anilistId }.distinct().size == delivered.size)
    val current = legacyLibraryState().watched.associateBy { it.anilistId }
    val settled = delivered.filter { it.anilistId > 0 && current[it.anilistId] == it }.map { it.anilistId }.toSet()
    settled.forEach { removeWatched(it) }
    return settled
}
