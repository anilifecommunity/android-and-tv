package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.MediaListEntry
import kotlinx.serialization.json.*

/** Compose before replacing the status cache; caller publishes launcher/cache effects after commit. */
internal fun MediaDatabase.Transaction.reconcileLegacyRemoteHistory(account: AccountScope, entries: List<MediaListEntry>,
    preferDub: Boolean): RemoteHistoryMerge {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    val visible = entries.filterNot { it.hiddenFromStatusLists }
    visible.forEach { entry ->
        require(entry.progress >= 0 && entry.updatedAt in 0..MAX_JSON_INTEGER / 1_000)
        entry.media?.let { require(it.id > 0 && (it.episodes == null || it.episodes >= 0)) }
    }
    val result = reconcileRemoteHistory(state.history, state.dismissals, visible, preferDub,
        remoteMovesOffWatching(state.remoteStatuses.associate { it.anilistId to it.status }, remoteListStatuses(visible)))
    val previous = state.history.associateBy { it.anilistId }
    val retained = result.history.mapTo(mutableSetOf()) { it.anilistId }
    removeLegacyHistory(account, previous.keys - retained)
    for (entry in result.history) if (entry != previous[entry.anilistId]) {
        // Counts cannot replace exact measurements with the seed's zero-valued clock.
        writeLegacyHistoryRow(entry, previous[entry.anilistId], entry.updatedAt, preserveClocks = true)
    }
    orderLegacyHistory(result.history)
    val dismissalIds = result.dismissals.mapTo(mutableSetOf()) { it.anilistId }
    state.dismissals.filter { it.anilistId !in dismissalIds }.forEach { remove(LocalCollection.ANIME_LOCAL, "dismissal:${it.anilistId}") }
    for (dismissal in result.dismissals) {
        val old = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "dismissal:${dismissal.anilistId}"))
        put(LocalEntity(old.collection, JsonObject(old.value + ("progressAtDismissal" to (dismissal.progressAtDismissal?.let(::JsonPrimitive) ?: JsonNull)))))
    }
    return result.copy(history = legacyLibraryState().history)
}
