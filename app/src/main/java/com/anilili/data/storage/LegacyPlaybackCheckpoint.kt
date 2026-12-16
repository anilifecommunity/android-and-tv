package com.anilili.data.storage

import com.anilili.data.library.MAX_RESUME_POINTS
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.privacy.IncognitoMode
import kotlinx.serialization.json.*

/** A clock changes its unit, not which episode Continue points at. */
internal fun MediaDatabase.Transaction.checkpointLegacyEpisode(account: AccountScope, anilistId: Int, episode: Double,
    positionMs: Long, durationMs: Long, privateSession: Boolean): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    if (privateSession || IncognitoMode.on) return false
    check(migrationComplete(LEGACY_RICH_MIGRATION)) { "Local anime library is not ready" }
    val ref = legacyAndroidAnimeRef(anilistId)
    val ordinal = legacyOrdinal(episode)
    require(positionMs in 0..MAX_JSON_INTEGER && durationMs in 0..MAX_JSON_INTEGER)
    val history = entity(LocalCollection.ANIME_LOCAL, "history:$anilistId") ?: return false
    val key = "${ref.kind}:${ref.mediaKey}"
    val library = requireNotNull(entity(LocalCollection.LIBRARY, key))
    val currentId = library.value["currentUnitId"]?.jsonPrimitive?.contentOrNull
    check(currentId != null && currentId.startsWith("legacy-episode:")) { "Current episode is missing" }
    val currentOrdinal = currentId.removePrefix("legacy-episode:")
    check(currentOrdinal == legacyOrdinal(currentOrdinal.toDouble())) { "Current episode identity differs" }
    val unitId = "legacy-episode:$ordinal"
    val previous = entity(LocalCollection.PROGRESS, "$key:unit:$unitId")
    val flags = entity(LocalCollection.ANIME_LOCAL, "unit:$anilistId:$unitId")
    val unwatched = flags?.value?.getValue("unwatched")?.jsonPrimitive?.boolean ?: false
    val boundary = library.value["legacyWatchedBefore"]?.jsonPrimitive?.contentOrNull?.toDouble()
    if (previous?.value?.get("completed")?.jsonPrimitive?.booleanOrNull == true ||
        flags?.value?.getValue("watched")?.jsonPrimitive?.boolean == true ||
        !unwatched && episode >= 1 && episode % 1.0 == 0.0 && boundary?.let { episode < it } == true) return false
    val isCurrent = currentId == unitId
    check(!isCurrent || previous != null) { "Current episode clock is missing" }
    if (positionMs == 0L && previous == null && flags == null) return false
    val now = System.currentTimeMillis()
    val value = JsonObject(previous?.value.orEmpty() + buildJsonObject {
        put("ref", previous?.value?.get("ref") ?: library.value.getValue("ref"))
        put("unitId", unitId); put("displayOrdinal", ordinal); put("positionMs", positionMs); put("durationMs", durationMs); put("completed", false)
    })
    // Validate measurements even if comparison would otherwise make this a no-op.
    val candidate = LocalEntity(LocalCollection.PROGRESS, value)
    var changed = false
    if (previous == null || previous.value - "updatedAt" != candidate.value - "updatedAt") {
        changed = put(LocalEntity(candidate.collection, JsonObject(candidate.value + ("updatedAt" to JsonPrimitive(now)))))
    }
    val top = if (positionMs > 0) animeResumeRows(ref, limit = MAX_RESUME_POINTS) else emptyList()
    val keepResume = positionMs > 0 && (top.size < MAX_RESUME_POINTS || top.any { it.key == "unit:$anilistId:$unitId" } ||
        episode > top.last().value.getValue("resumeKey").jsonPrimitive.content.toDouble())
    val annotation = legacyLocalRow("unit", anilistId) {
        put("unitId", unitId); put("watched", false); put("unwatched", unwatched)
        put("resumeKey", if (keepResume) JsonPrimitive(ordinal) else JsonNull)
    }
    if (put(annotation)) changed = true
    if (positionMs > 0) {
        while (true) {
            val trimmed = animeResumeRows(ref, offset = MAX_RESUME_POINTS)
            if (trimmed.isEmpty()) break
            for (row in trimmed) {
                put(LocalEntity(row.collection, JsonObject(row.value + ("resumeKey" to JsonNull))))
                changed = true
            }
        }
    }
    if (!changed) return false
    put(LocalEntity(history.collection, JsonObject(history.value + buildJsonObject { put("updatedAt", now); put("fromRemote", false) })))
    put(LocalEntity(library.collection, JsonObject(library.value + ("updatedAt" to JsonPrimitive(now)))))
    return true
}
