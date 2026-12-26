package com.anilili.data.storage

import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.privacy.IncognitoMode
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val EXTERNAL_RETURN_SETTING = Regex("externalReturn-[0-9a-f]{64}")

/** Device-local numeric launch clock, never a stream URL or tracker credential. */
@Serializable
data class ExternalProgressBaseline(val historyEpisode: Double?, val historyPosition: Long?, val historyDuration: Long?,
    val historyUpdatedAt: Long?, val unitPosition: Long?, val unitDuration: Long?, val unitUpdatedAt: Long?, val watched: Boolean) {
    override fun toString() = "ExternalProgressBaseline"
}
private fun receiptKey(id: String): String {
    require(UUID.fromString(id).toString() == id)
    return "externalReturn-" + trackerSessionKey(id)
}

/** Numeric result only; no URL, player Intent, provider credential or arbitrary result extra. */
internal class LegacyExternalReturn(val receiptId: String, val animeId: Int, val episode: Double,
    val positionMs: Long, val durationMs: Long, val watched: Boolean, val totalEpisodes: Int?,
    val nextEpisode: Double?, val nextTitle: String?, val baseline: ExternalProgressBaseline? = null) {
    init {
        receiptKey(receiptId); legacyAndroidAnimeRef(animeId); legacyOrdinal(episode); nextEpisode?.let(::legacyOrdinal)
        require(positionMs in 0..MAX_JSON_INTEGER && durationMs in 0..MAX_JSON_INTEGER)
        require(totalEpisodes == null || totalEpisodes >= 0)
        require(nextTitle == null || nextTitle.length <= 1024)
    }
    override fun toString() = "LegacyExternalReturn"
}

internal class LegacyExternalSnapshot(val animeId: Int, val episode: Double, val title: String,
    val history: HistoryEntry?, val unit: LocalEntity?, val watched: Boolean) {
    internal fun baseline() = ExternalProgressBaseline(history?.episodeNumber, history?.positionMs, history?.durationMs,
        history?.updatedAt, unit?.value?.get("positionMs")?.jsonPrimitive?.longOrNull,
        unit?.value?.get("durationMs")?.jsonPrimitive?.longOrNull, unit?.value?.get("updatedAt")?.jsonPrimitive?.longOrNull, watched)
    internal fun samePosition(other: LegacyExternalSnapshot): Boolean = animeId == other.animeId && episode == other.episode &&
        history == other.history && unit == other.unit && watched == other.watched
    override fun toString() = "LegacyExternalSnapshot"
}

internal enum class ExternalReturnApply { APPLIED, ALREADY_APPLIED, CHANGED, REVIEW_REQUIRED, PRIVATE }

internal fun MediaDatabase.Transaction.externalReturnApplied(receiptId: String): Boolean =
    entity(LocalCollection.LOCAL_SETTING, receiptKey(receiptId)) != null

internal fun MediaDatabase.Transaction.forgetExternalReturn(account: AccountScope, receiptId: String) {
    requireLocalMutation(); requireAccountScope(account)
    remove(LocalCollection.LOCAL_SETTING, receiptKey(receiptId))
}

internal fun MediaDatabase.Transaction.externalReturnSnapshot(animeId: Int, episode: Double): LegacyExternalSnapshot {
    val ref = legacyAndroidAnimeRef(animeId)
    val state = legacyLibraryState()
    val history = state.history.firstOrNull { it.anilistId == animeId }
    val library = entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")
    val unit = entity(LocalCollection.PROGRESS, "${ref.kind}:${ref.mediaKey}:unit:legacy-episode:${legacyOrdinal(episode)}")
    val watched = history?.isEpisodeWatched(episode) == true || unit?.value?.get("completed")?.jsonPrimitive?.booleanOrNull == true ||
        history == null && state.watched.any { it.anilistId == animeId }
    return LegacyExternalSnapshot(animeId, episode, history?.title ?: library?.value?.get("title")?.jsonPrimitive?.contentOrNull ?: "Anime #$animeId",
        history, unit, watched)
}

/** Position, completion/event and private acknowledgment share ONE native transaction. */
internal fun MediaDatabase.Transaction.applyLegacyExternalReturn(account: AccountScope, result: LegacyExternalReturn,
    physical: PhysicalProgressOrigin?, reviewed: Boolean, expected: LegacyExternalSnapshot?, markLocally: Boolean,
    dismissal: DismissedRemoteRow?, queueSavedSync: Boolean, targets: List<LegacyTrackerTarget>, threshold: Int,
    preferDub: Boolean = false): ExternalReturnApply {
    requireLocalMutation(); requireAccountScope(account)
    if (externalReturnApplied(result.receiptId)) return ExternalReturnApply.ALREADY_APPLIED
    if (IncognitoMode.on) return ExternalReturnApply.PRIVATE
    val before = externalReturnSnapshot(result.animeId, result.episode)
    if (expected != null && !expected.samePosition(before)) return ExternalReturnApply.CHANGED
    require(reviewed || expected == null)
    val ref = legacyAndroidAnimeRef(result.animeId)
    if (!reviewed) requirePhysicalProgress(physical, ref.target)
    if (!reviewed && (result.baseline == null || result.baseline != before.baseline())) return ExternalReturnApply.REVIEW_REQUIRED
    if (!result.watched && before.watched || !reviewed && before.history == null) return ExternalReturnApply.REVIEW_REQUIRED
    // A handoff before the first checkpoint may still have another episode in Continue.
    // Keep the receipt for review when the current row cannot accept this completion.
    if (!reviewed && result.watched && !before.watched && before.history?.episodeNumber != result.episode)
        return ExternalReturnApply.REVIEW_REQUIRED
    if (reviewed) {
        requireNotNull(expected) { "Review the current position before applying this result" }
        require(targets.isEmpty() && !queueSavedSync) { "Reviewed historical results are local choices" }
        if (!before.watched) {
            adoptPhysicalProgress(setOf(ref.target))
            val previous = before.history
            val retained = previous?.resumePoints.orEmpty().toMutableMap()
            if (previous != null && previous.episodeNumber != result.episode && previous.positionMs > 0 && !previous.isEpisodeWatched(previous.episodeNumber))
                retained[legacyOrdinal(previous.episodeNumber)] = EpisodeResume(previous.positionMs, previous.durationMs)
            val entry = previous?.copy(episodeNumber = result.episode, episodeTitle = null, positionMs = result.positionMs,
                durationMs = result.durationMs, fromRemote = false, resumePoints = retained)
                ?: HistoryEntry(result.animeId, before.title, null, result.episode, provider = AUTO_PROVIDER,
                    category = if (preferDub) "dub" else "sub", positionMs = result.positionMs, durationMs = result.durationMs)
            upsertLegacyHistory(account, entry, automatic = false, privateSession = false, preserveClocks = true)
        }
    }
    if (!before.watched) {
        if (result.durationMs > 0) checkpointLegacyEpisode(account, result.animeId, result.episode, result.positionMs, result.durationMs, false)
        if (result.watched) completeLegacyEpisode(account, result.animeId, result.episode, result.nextEpisode, result.nextTitle,
            result.totalEpisodes?.let { result.episode >= it } == true, result.totalEpisodes, false, markLocally, dismissal,
            queueSavedSync, deliveryTargets = targets, deliveryThresholdPercent = threshold)
    }
    put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", receiptKey(result.receiptId)); put("value", "applied") }))
    return ExternalReturnApply.APPLIED
}
