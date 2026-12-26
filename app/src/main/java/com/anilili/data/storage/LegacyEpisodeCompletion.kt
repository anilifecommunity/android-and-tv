package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.privacy.IncognitoMode
import java.time.LocalDate
import kotlinx.serialization.json.*

/** UPDATED moves Continue without another completion delivery. */
internal enum class LegacyCompletionResult { IGNORED, UPDATED, COMPLETED }

/** Apply within the caller's IO transaction; external effects run only after its successful return. */
internal fun MediaDatabase.Transaction.completeLegacyEpisode(
    account: AccountScope, anilistId: Int, watchedEpisode: Double, nextEpisode: Double?, nextEpisodeTitle: String?,
    seriesCompleted: Boolean, totalEpisodes: Int?, privateSession: Boolean, markLocally: Boolean,
    dismissal: DismissedRemoteRow?, queueSavedSync: Boolean, today: LocalDate = LocalDate.now(),
    deliveryTargets: List<LegacyTrackerTarget> = emptyList(), deliveryThresholdPercent: Int = 80,
    playbackClock: EpisodeResume? = null,
): LegacyCompletionResult {
    requireLocalMutation(); requireAccountScope(account)
    if (privateSession || IncognitoMode.on) return LegacyCompletionResult.IGNORED
    val ordinal = legacyOrdinal(watchedEpisode)
    nextEpisode?.let(::legacyOrdinal)
    require(totalEpisodes == null || totalEpisodes >= 0)
    require(dismissal == null || dismissal.anilistId == anilistId)
    val state = legacyLibraryState()
    val existing = state.history.firstOrNull { it.anilistId == anilistId } ?: return LegacyCompletionResult.IGNORED
    if (existing.episodeNumber != watchedEpisode) return LegacyCompletionResult.IGNORED
    val updated = historyAfterEpisodeWatched(existing, watchedEpisode, nextEpisode, nextEpisodeTitle, seriesCompleted)
    if (updated == existing) return LegacyCompletionResult.IGNORED
    val ref = legacyAndroidAnimeRef(anilistId)
    val libraryKey = "${ref.kind}:${ref.mediaKey}"
    val library = requireNotNull(entity(LocalCollection.LIBRARY, libraryKey))
    val history = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "history:$anilistId"))
    val now = System.currentTimeMillis()
    val unitId = "legacy-episode:$ordinal"
    val progress = requireNotNull(entity(LocalCollection.PROGRESS, "$libraryKey:unit:$unitId"))
    val firstCompletion = progress.value["completed"]?.jsonPrimitive?.booleanOrNull != true
    val countActivity = shouldRecordWatchActivity(existing, watchedEpisode)
    if (firstCompletion || countActivity) {
        put(LocalEntity(progress.collection, JsonObject(progress.value + buildJsonObject { put("completed", true); put("updatedAt", now) })))
    }
    put(legacyLocalRow("unit", anilistId) {
        put("unitId", unitId); put("watched", true); put("unwatched", false); put("resumeKey", JsonNull)
    })
    val nextLibrary = library.value.toMutableMap()
    nextLibrary["updatedAt"] = JsonPrimitive(now)
    if (updated == null) {
        remove(LocalCollection.ANIME_LOCAL, history.key)
        nextLibrary.remove("currentUnitId")
    } else {
        val nextOrdinal = legacyOrdinal(updated.episodeNumber)
        val nextId = "legacy-episode:$nextOrdinal"
        nextLibrary["currentUnitId"] = JsonPrimitive(nextId)
        put(LocalEntity(history.collection, JsonObject(history.value + buildJsonObject {
            put("episodeTitle", updated.episodeTitle?.let(::JsonPrimitive) ?: JsonNull)
            put("fromRemote", false); put("updatedAt", now)
        })))
        if (nextId != unitId) {
            val previous = entity(LocalCollection.PROGRESS, "$libraryKey:unit:$nextId")?.value.orEmpty()
            val position = previous["positionMs"]?.jsonPrimitive?.longOrNull ?: updated.positionMs
            val duration = previous["durationMs"]?.jsonPrimitive?.longOrNull ?: updated.durationMs
            val watched = previous["completed"]?.jsonPrimitive?.booleanOrNull == true || updated.episodeNumber in updated.watchedEpisodes
            put(LocalEntity(LocalCollection.PROGRESS, JsonObject(previous + buildJsonObject {
                put("ref", previous["ref"] ?: library.value.getValue("ref")); put("unitId", nextId); put("displayOrdinal", nextOrdinal)
                put("positionMs", position); put("durationMs", duration); put("completed", watched); put("updatedAt", now)
            })))
            put(legacyLocalRow("unit", anilistId) {
                put("unitId", nextId); put("watched", watched); put("unwatched", !watched && updated.episodeNumber in updated.unwatchedEpisodes)
                put("resumeKey", if (!watched && position > 0) JsonPrimitive(nextOrdinal) else JsonNull)
            })
        }
    }
    fun appendedPosition(role: String, lastId: Int?): Int {
        if (lastId == null) return 0
        val value = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "$role:$lastId")).value.getValue("position").jsonPrimitive.int
        check(value < Int.MAX_VALUE) { "Local library order is full" }
        return value + 1
    }
    if (seriesCompleted && markLocally) {
        val saved = state.watchlist.firstOrNull { it.anilistId == anilistId }
        if (state.watched.none { it.anilistId == anilistId }) {
            for (entry in state.watched) {
                val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "watched:${entry.anilistId}"))
                val position = row.value.getValue("position").jsonPrimitive.int
                check(position < Int.MAX_VALUE) { "Local library order is full" }
                put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(position + 1)))))
            }
            put(legacyLocalRow("watched", anilistId) {
                put("title", existing.title); put("poster", existing.cover?.let(::JsonPrimitive) ?: JsonNull)
                put("format", saved?.format?.let(::JsonPrimitive) ?: JsonNull); put("averageScore", saved?.averageScore?.let(::JsonPrimitive) ?: JsonNull)
                put("episodes", totalEpisodes?.let(::JsonPrimitive) ?: JsonNull); put("position", 0)
            })
            nextLibrary["watchedAt"] = JsonPrimitive(now)
        }
        if (saved != null) {
            remove(LocalCollection.ANIME_LOCAL, "saved:$anilistId"); nextLibrary.remove("savedAt")
            if (queueSavedSync && anilistId > 0 && anilistId !in state.pendingSavedSync) {
                put(legacyLocalRow("pending", anilistId) { put("position", appendedPosition("pending", state.pendingSavedSync.lastOrNull())) })
            }
        }
    }
    if (updated == null && dismissal != null) {
        val previous = entity(LocalCollection.ANIME_LOCAL, "dismissal:$anilistId")
        put(legacyLocalRow("dismissal", anilistId) {
            put("progressAtDismissal", dismissal.progressAtDismissal?.let(::JsonPrimitive) ?: JsonNull)
            put("position", previous?.value?.getValue("position") ?: JsonPrimitive(appendedPosition("dismissal", state.dismissals.lastOrNull()?.anilistId)))
        })
    }
    put(LocalEntity(LocalCollection.LIBRARY, JsonObject(nextLibrary)))
    if (countActivity) {
        val day = today.toEpochDay()
        val count = state.activityDays[day] ?: 0
        check(count < Int.MAX_VALUE) { "Local activity count is full" }
        put(legacyLocalRow("activity") { put("day", day); put("count", count + 1) })
        state.activityDays.keys.filter { it <= day - WatchActivityStore.KEEP_DAYS }.forEach {
            remove(LocalCollection.ANIME_LOCAL, "activity:$it")
        }
    }
    val result = if (firstCompletion || countActivity || seriesCompleted) LegacyCompletionResult.COMPLETED else LegacyCompletionResult.UPDATED
    // Live players finish before the throttled checkpoint write. Once the row advances, a
    // later checkpoint cannot enqueue this episode. External returns checkpoint here first.
    val clock = playbackClock ?: EpisodeResume(existing.positionMs, existing.durationMs)
    if (result == LegacyCompletionResult.COMPLETED && anilistId > 0 &&
        eligibleLegacyEpisodeProgress(watchedEpisode, clock.positionMs, clock.durationMs, deliveryThresholdPercent)) {
        queueLegacyProgress(account, anilistId, unitId, watchedEpisode.toInt(), totalEpisodes, deliveryTargets)
    }
    return result
}
