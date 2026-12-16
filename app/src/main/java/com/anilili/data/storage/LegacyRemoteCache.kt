package com.anilili.data.storage

import com.anilili.data.library.RemoteListScore
import com.anilili.data.library.RemoteListStatus
import com.anilili.data.model.legacyAndroidAnimeRef
import kotlinx.serialization.json.*

/** Remote-only cache entries do not become local library titles. */
internal fun MediaDatabase.Transaction.replaceLegacyRemoteCache(account: AccountScope,
    statuses: List<RemoteListStatus>, scores: List<RemoteListScore>): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    require(statuses.all { it.anilistId > 0 } && statuses.map { it.anilistId }.distinct().size == statuses.size)
    require(scores.all { it.anilistId > 0 } && scores.map { it.anilistId }.distinct().size == scores.size)
    val statusRows = statuses.mapIndexed { index, row -> legacyLocalRow("remote-status", row.anilistId) {
        put("status", row.status); put("position", index)
    } }
    val scoreRows = scores.mapIndexed { index, row -> legacyLocalRow("remote-score", row.anilistId) {
        put("score", row.score); put("position", index)
    } }
    val state = legacyLibraryState()
    val statusById = statuses.associate { it.anilistId to it.status }
    val scoreById = scores.associate { it.anilistId to it.score }
    var changed = false
    for (row in state.remoteStatuses) if (row.anilistId !in statusById && remove(LocalCollection.ANIME_LOCAL, "remote-status:${row.anilistId}")) changed = true
    for (row in state.remoteScores) if (row.anilistId !in scoreById && remove(LocalCollection.ANIME_LOCAL, "remote-score:${row.anilistId}")) changed = true
    (statusRows + scoreRows).forEach { if (put(it)) changed = true }
    val ids = statusById.keys + scoreById.keys + state.remoteStatuses.map { it.anilistId } + state.remoteScores.map { it.anilistId }
    for (id in ids) {
        val ref = legacyAndroidAnimeRef(id)
        val library = entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}") ?: continue
        val value = JsonObject(library.value - setOf("status", "score") + buildJsonObject {
            statusById[id]?.let { put("status", it) }; scoreById[id]?.let { put("score", it) }
        })
        if (value != library.value) {
            if (put(LocalEntity(library.collection, JsonObject(value + ("updatedAt" to JsonPrimitive(System.currentTimeMillis())))))) changed = true
        }
    }
    return changed
}
