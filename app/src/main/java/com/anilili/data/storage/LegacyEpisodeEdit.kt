package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import kotlinx.serialization.json.*

/** Explicit eye controls are manual even during incognito; no activity or provider call occurs here. */
internal fun MediaDatabase.Transaction.editLegacyEpisode(account: AccountScope, anilistId: Int, episodeNumber: Double,
    watched: Boolean, title: String?, cover: String?, preferDub: Boolean, airedEpisodes: List<EpisodeStop>,
    totalEpisodes: Int?, markLocally: Boolean, queueSavedSync: Boolean,
    deliveryTargets: List<LegacyTrackerTarget> = emptyList()): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val ordinal = legacyOrdinal(episodeNumber)
    airedEpisodes.forEach { legacyOrdinal(it.number) }
    require(totalEpisodes == null || totalEpisodes >= 0)
    val state = legacyLibraryState()
    val ref = legacyAndroidAnimeRef(anilistId); val key = "${ref.kind}:${ref.mediaKey}"
    val existing = state.history.firstOrNull { it.anilistId == anilistId } ?: run {
        val library = entity(LocalCollection.LIBRARY, key)?.value
        val seedTitle = title ?: library?.get("title")?.jsonPrimitive?.contentOrNull ?: return false
        val flags = buildList {
            var after: String? = null
            while (true) {
                val page = animeUnitRows(ref, after); addAll(page.map { it.value })
                if (page.size < 1000) break
                after = page.last().key
            }
        }
        fun numbers(field: String) = flags.filter { it.getValue(field).jsonPrimitive.boolean }
            .map { it.getValue("unitId").jsonPrimitive.content.removePrefix("legacy-episode:").toDouble() }.toSet()
        val resumes = flags.filter { it.getValue("resumeKey") != JsonNull }.associate { flag ->
            val unit = flag.getValue("unitId").jsonPrimitive.content
            val clock = requireNotNull(entity(LocalCollection.PROGRESS, "$key:unit:$unit")).value
            flag.getValue("resumeKey").jsonPrimitive.content to EpisodeResume(clock["positionMs"]?.jsonPrimitive?.longOrNull ?: 0,
                clock["durationMs"]?.jsonPrimitive?.longOrNull ?: 0)
        }
        val current = entity(LocalCollection.PROGRESS, "$key:unit:legacy-episode:$ordinal")?.value
        HistoryEntry(anilistId, seedTitle, cover ?: library?.get("poster")?.jsonPrimitive?.contentOrNull, episodeNumber,
            provider = AUTO_PROVIDER, category = if (preferDub) "dub" else "sub",
            positionMs = current?.get("positionMs")?.jsonPrimitive?.longOrNull ?: 0,
            durationMs = current?.get("durationMs")?.jsonPrimitive?.longOrNull ?: 0,
            watchedEpisodes = numbers("watched"), unwatchedEpisodes = numbers("unwatched"), resumePoints = resumes,
            inferredWatchedBefore = library?.get("legacyWatchedBefore")?.jsonPrimitive?.contentOrNull?.toDouble())
    }
    val updated = historyAfterEpisodeToggled(existing, episodeNumber, watched, airedEpisodes)?.copy(fromRemote = false) ?: return false
    upsertLegacyHistory(account, updated, automatic = false, privateSession = false, preserveClocks = true)
    if (watched && markLocally && finishesSeries(maxOf(updated.furthestWatchedEpisode() ?: episodeNumber, episodeNumber).toInt(), totalEpisodes)) {
        val saved = state.watchlist.firstOrNull { it.anilistId == anilistId }
        editLegacyWatched(account, WatchedEntry(anilistId, updated.title, updated.cover, saved?.format, saved?.averageScore, totalEpisodes),
            watched = true, removeContinue = false, queueSavedDelivery = queueSavedSync)
    }
    if (watched && anilistId > 0) {
        val progress = maxOf(updated.furthestWatchedEpisode() ?: episodeNumber, episodeNumber).toInt()
        if (progress > 0) queueLegacyProgress(account, anilistId, "legacy-episode:$ordinal", progress, totalEpisodes, deliveryTargets)
    }
    if (!watched) for (target in deliveryTargets) cancelLegacyProgress(account, target, anilistId, "legacy-episode:$ordinal")
    return true
}
