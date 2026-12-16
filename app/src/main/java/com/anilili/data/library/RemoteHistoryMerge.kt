package com.anilili.data.library

import com.anilili.data.model.MediaListEntry

internal data class RemoteHistoryMerge(
    val history: List<HistoryEntry>,
    val dismissals: List<DismissedRemoteRow>,
    val remoteProgress: Map<Int, Int>,
    val finishedElsewhere: List<Int>,
    val reconciled: List<Pair<HistoryEntry, HistoryEntry>>,
)

/** Reuse one policy for facade and transactional refresh; callers supply status-visible entries. */
internal fun reconcileRemoteHistory(history: List<HistoryEntry>, dismissals: Collection<DismissedRemoteRow>,
    entries: List<MediaListEntry>, preferDub: Boolean, movedOffWatching: Set<Int> = emptySet()): RemoteHistoryMerge {
    val completedLength = entries.filter { it.status == "COMPLETED" }
        .mapNotNull { entry -> entry.media?.let { it.id to it.episodes } }.toMap()
    val (finished, stored) = history.filterNot { it.fromRemote }.partition { row ->
        row.anilistId in movedOffWatching || row.anilistId in completedLength &&
            isFinishedSeriesLeftover(row, "COMPLETED", completedLength[row.anilistId])
    }
    val watching = entries.filter { it.status == "CURRENT" || it.status == "REPEATING" }
        .mapNotNull { entry -> entry.media?.let { it.id to entry } }.toMap()
    val progress = watching.mapValues { (_, entry) -> entry.progress }
    val retained = retainedDismissals(dismissals, progress)
    val dismissedIds = retained.mapTo(mutableSetOf()) { it.anilistId }
    val reconciled = mutableListOf<Pair<HistoryEntry, HistoryEntry>>()
    val local = stored.map { row ->
        val remote = watching[row.anilistId] ?: return@map row
        historyAfterRemoteProgress(row, remote.progress, remote.updatedAt * 1_000L, remote.media?.episodes, remote.media?.airedEpisodes)
            ?.also { reconciled += row to it } ?: row
    }
    val localIds = local.mapTo(mutableSetOf()) { it.anilistId }
    val seeded = entries.mapNotNull { entry ->
        if (entry.status != "CURRENT" && entry.status != "REPEATING") return@mapNotNull null
        val media = entry.media ?: return@mapNotNull null
        if (media.id in dismissedIds || media.id in localIds) return@mapNotNull null
        val episode = remoteRowEpisode(entry.progress, media.episodes, media.airedEpisodes) ?: return@mapNotNull null
        HistoryEntry(media.id, media.title.preferred, media.coverImage.best, episode.toDouble(),
            provider = AUTO_PROVIDER, category = if (preferDub) "dub" else "sub", updatedAt = entry.updatedAt * 1_000L,
            fromRemote = true).withWatchedThrough(entry.progress)
    }
    return RemoteHistoryMerge(mergedHistory(local, seeded, LibraryStore.MAX_HISTORY), retained, progress,
        finished.map { it.anilistId }, reconciled)
}
