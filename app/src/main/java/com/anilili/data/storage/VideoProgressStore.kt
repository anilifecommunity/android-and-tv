package com.anilili.data.storage

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.settings.SettingsStore
import com.anilili.data.settings.WATCHED_THRESHOLD_MAX_PERCENT
import com.anilili.data.settings.WATCHED_THRESHOLD_MIN_PERCENT
import kotlinx.serialization.json.*

internal data class VideoPosition(val positionMs: Long, val durationMs: Long, val completed: Boolean)

/** Typed video positions share the portable transaction/outbox, without inventing tracker identities. */
internal class VideoProgressStore(private val database: MediaDatabase) {
    suspend fun captureProgressOrigin(account: AccountScope): PhysicalProgressOrigin = database.transaction(account.profileId) {
        requireAccountScope(account); physicalProgressOrigin()
    }
    private fun record(ref: MediaRef, unitId: String) = LocalEntity(LocalCollection.PROGRESS, buildJsonObject {
        require(ref.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV))
        put("ref", storageJson.encodeToJsonElement(ref)); put("unitId", unitId)
    })

    private fun position(row: JsonObject) = VideoPosition(row["positionMs"]?.jsonPrimitive?.longOrNull ?: 0,
        row["durationMs"]?.jsonPrimitive?.longOrNull ?: 0, row["completed"]?.jsonPrimitive?.booleanOrNull == true)

    /** Most recent first, restricted to the exact units available from this source. */
    suspend fun moviePositions(account: AccountScope, ref: MediaRef, ids: Set<String>): Map<String, VideoPosition> =
        database.transaction(account.profileId) {
            requireAccountScope(account)
            val result = linkedMapOf<String, VideoPosition>()
            forEachMoviePosition(ref) { row ->
                val unit = row["unitId"]?.jsonPrimitive?.contentOrNull
                if (unit != null && unit in ids) result[unit] = position(row)
            }
            result
        }

    suspend fun markMovieWatched(account: AccountScope, ref: MediaRef, unitId: String, watched: Boolean,
        origin: PhysicalProgressOrigin) {
        require(ref.kind == MediaKind.MOVIE || ref.kind == MediaKind.TV)
        val base = record(ref, unitId)
        database.transaction(account.profileId) {
            requireAccountScope(account)
            requirePhysicalProgress(origin, ref.target)
            check(!IncognitoMode.on)
            val previous = entity(base.collection, base.key)?.value.orEmpty()
            val duration = previous["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L
            put(LocalEntity(base.collection, JsonObject(previous + base.value + buildJsonObject {
                put("positionMs", if (watched) duration else 0L)
                put("durationMs", duration)
                put("completed", watched)
                put("updatedAt", System.currentTimeMillis())
            })))
        }
    }

    suspend fun get(account: AccountScope, ref: MediaRef, unitId: String): VideoPosition? {
        val key = record(ref, unitId).key
        return database.transaction(account.profileId) {
            requireAccountScope(account)
            entity(LocalCollection.PROGRESS, key)?.value?.let(::position)
        }
    }

    suspend fun save(account: AccountScope, ref: MediaRef, unitId: String, positionMs: Long, durationMs: Long,
        privateSession: Boolean, thresholdPercent: Int = SettingsStore.watchedThresholdPercent.value, history: SourceHistoryWrite? = null,
        origin: PhysicalProgressOrigin? = null) {
        require(positionMs >= 0 && durationMs >= 0)
        val base = record(ref, unitId)
        history?.requireMatches(account.profileId, ref, unitId)
        require(history == null || history.account == account)
        // Validate the platform measurements before a missing-duration fallback can hide invalid input.
        LocalEntity(base.collection, JsonObject(base.value + mapOf("positionMs" to JsonPrimitive(positionMs), "durationMs" to JsonPrimitive(durationMs))))
        database.transaction(account.profileId) {
            requireAccountScope(account)
            if (privateSession || IncognitoMode.on) return@transaction
            requirePhysicalProgress(origin, ref.target)
            val previous = entity(base.collection, base.key)?.value.orEmpty()
            val duration = durationMs.takeIf { it > 0 } ?: previous["durationMs"]?.jsonPrimitive?.longOrNull ?: 0
            val position = if (duration > 0) positionMs.coerceAtMost(duration) else positionMs
            val threshold = thresholdPercent.coerceIn(WATCHED_THRESHOLD_MIN_PERCENT, WATCHED_THRESHOLD_MAX_PERCENT) / 100.0
            val completed = previous["completed"]?.jsonPrimitive?.booleanOrNull == true ||
                durationMs > 0 && positionMs.toDouble() / durationMs >= threshold
            put(LocalEntity(base.collection, JsonObject(previous + base.value + buildJsonObject {
                put("positionMs", position); put("durationMs", duration); put("completed", completed)
                put("updatedAt", System.currentTimeMillis())
            })))
            if (positionMs > 0) history?.apply(this)
        }
    }
}
