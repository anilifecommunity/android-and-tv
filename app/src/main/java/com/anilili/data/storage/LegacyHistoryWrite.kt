package com.anilili.data.storage

import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.privacy.IncognitoMode
import kotlinx.serialization.json.*

/** Explicit replacement for playback start/manual edits; ticks use checkpointLegacyEpisode. */
internal fun MediaDatabase.Transaction.upsertLegacyHistory(
    account: AccountScope, entry: HistoryEntry, automatic: Boolean, privateSession: Boolean, preserveClocks: Boolean = false,
): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    if (automatic && (privateSession || IncognitoMode.on)) return false
    val state = legacyLibraryState()
    val previousHistory = state.history.firstOrNull { it.anilistId == entry.anilistId }
    val now = System.currentTimeMillis()
    writeLegacyHistoryRow(entry, previousHistory, now, preserveClocks)
    val ordered = sortHistoryLatestFirst(listOf(entry.copy(updatedAt = now)) + state.history.filter { it.anilistId != entry.anilistId })
    orderLegacyHistory(ordered.take(LibraryStore.MAX_HISTORY))
    val evicted = ordered.drop(LibraryStore.MAX_HISTORY).map { it.anilistId }.toSet()
    if (evicted.isNotEmpty()) removeLegacyHistory(account, evicted)
    remove(LocalCollection.ANIME_LOCAL, "dismissal:${entry.anilistId}")
    return true
}

/** A backup is a dated merge, not a new playback event. No launcher/tracker work occurs here. */
internal fun MediaDatabase.Transaction.restoreLegacyHistory(account: AccountScope, entries: List<HistoryEntry>): Int {
    requireLocalMutation(); requireAccountScope(account)
    val before = legacyLibraryState().history
    // Validate even losing/evicted candidates before touching any row.
    for (entry in entries) {
        require(entry.updatedAt in 0..MAX_JSON_INTEGER)
        historyClocks(entry)
        historyAnnotation(entry, entry.updatedAt)
    }
    val retained = mergedHistory(before, entries, LibraryStore.MAX_HISTORY)
    if (retained == before) return 0
    val previous = before.associateBy { it.anilistId }
    // Remove only final losers. Per-row cap enforcement could otherwise evict a surviving row
    // before its turn, losing the old flags needed by its replacement.
    val ids = retained.map { it.anilistId }.toSet()
    removeLegacyHistory(account, before.map { it.anilistId }.filter { it !in ids }.toSet())
    for (entry in retained) if (entry != previous[entry.anilistId]) {
        writeLegacyHistoryRow(entry, previous[entry.anilistId], entry.updatedAt, restoring = true)
    }
    orderLegacyHistory(retained)
    return legacyLibraryState().history.count { it != previous[it.anilistId] }
}

private fun historyClocks(entry: HistoryEntry): LinkedHashMap<String, Pair<Double, EpisodeResume>> {
    legacyAndroidAnimeRef(entry.anilistId)
    val ordinal = legacyOrdinal(entry.episodeNumber)
    entry.watchedEpisodes.forEach { legacyOrdinal(it) }
    entry.unwatchedEpisodes.forEach { legacyOrdinal(it) }
    entry.inferredWatchedBefore?.let(::legacyOrdinal)
    require(entry.positionMs in 0..MAX_JSON_INTEGER && entry.durationMs in 0..MAX_JSON_INTEGER)
    val resumes = linkedMapOf<String, Pair<Double, EpisodeResume>>()
    entry.resumePoints.forEach { (raw, clock) ->
        val number = raw.toDoubleOrNull() ?: throw IllegalArgumentException("Invalid legacy resume key")
        require(clock.positionMs in 0..MAX_JSON_INTEGER && clock.durationMs in 0..MAX_JSON_INTEGER)
        require(resumes.put(legacyOrdinal(number), number to clock) == null) { "Ambiguous legacy resume keys" }
    }
    if (ordinal !in resumes) resumes[ordinal] = entry.episodeNumber to EpisodeResume(entry.positionMs, entry.durationMs)
    return resumes
}

private fun historyAnnotation(entry: HistoryEntry, updatedAt: Long) = legacyLocalRow("history", entry.anilistId) {
    put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
    put("episodeTitle", entry.episodeTitle?.let(::JsonPrimitive) ?: JsonNull)
    put("provider", entry.provider); put("category", entry.category); put("fromRemote", entry.fromRemote)
    put("position", 0); put("updatedAt", updatedAt)
}

internal fun MediaDatabase.Transaction.orderLegacyHistory(rows: List<HistoryEntry>) {
    for ((position, row) in rows.withIndex()) {
        val metadata = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "history:${row.anilistId}"))
        put(LocalEntity(metadata.collection, JsonObject(metadata.value + ("position" to JsonPrimitive(position)))))
    }
}

internal fun MediaDatabase.Transaction.writeLegacyHistoryRow(entry: HistoryEntry, previousHistory: HistoryEntry?,
    updatedAt: Long, preserveClocks: Boolean = false, restoring: Boolean = false) {
    val ref = legacyAndroidAnimeRef(entry.anilistId)
    val key = "${ref.kind}:${ref.mediaKey}"
    val previous = entity(LocalCollection.LIBRARY, key)?.value.orEmpty()
    val ordinal = legacyOrdinal(entry.episodeNumber)
    val resumes = historyClocks(entry)
    val resumeKeys = entry.resumePoints.keys.map { legacyOrdinal(it.toDouble()) }.toSet()
    val display = resumes.values.filter { legacyOrdinal(it.first) in resumeKeys &&
        it.second.positionMs > 0 && !entry.isEpisodeWatched(it.first) }
        .sortedByDescending { it.first }.take(MAX_RESUME_POINTS).map { legacyOrdinal(it.first) }.toSet()
    val libraryTime = previous["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0
    val keepInference = restoring && "updatedAt" in previous && libraryTime >= updatedAt
    put(LocalEntity(LocalCollection.LIBRARY, JsonObject(previous - "legacyWatchedBefore" + buildJsonObject {
        put("ref", previous["ref"] ?: storageJson.encodeToJsonElement(ref))
        put("title", entry.title); put("poster", entry.cover?.let(::JsonPrimitive) ?: JsonNull)
        put("currentUnitId", "legacy-episode:$ordinal"); put("updatedAt", if (restoring || preserveClocks) maxOf(libraryTime, updatedAt) else updatedAt)
        if (keepInference) previous["legacyWatchedBefore"]?.let { put("legacyWatchedBefore", it) }
        else entry.inferredWatchedBefore?.let { put("legacyWatchedBefore", legacyOrdinal(it)) }
    })))
    val hiddenUnits = if (restoring) buildList {
        var after: String? = null
        while (true) {
            val page = animeUnitRows(ref, after); addAll(page)
            if (page.size < 1000) break
            after = page.last().key
        }
    } else emptyList()
    val numbers = entry.watchedEpisodes + entry.unwatchedEpisodes + resumes.values.map { it.first } +
        previousHistory?.watchedEpisodes.orEmpty() + previousHistory?.unwatchedEpisodes.orEmpty() +
        previousHistory?.resumePoints.orEmpty().keys.map { it.toDouble() } +
        hiddenUnits.map { it.value.getValue("unitId").jsonPrimitive.content.removePrefix("legacy-episode:").toDouble() }
    for (number in numbers) {
        val unitOrdinal = legacyOrdinal(number)
        val unitId = "legacy-episode:$unitOrdinal"
        val old = entity(LocalCollection.PROGRESS, "$key:unit:$unitId")?.value.orEmpty()
        if (restoring && old["updatedAt"]?.jsonPrimitive?.longOrNull?.let { it >= updatedAt } == true) continue
        put(LocalEntity(LocalCollection.PROGRESS, JsonObject(old + buildJsonObject {
            put("ref", old["ref"] ?: previous["ref"] ?: storageJson.encodeToJsonElement(ref))
            put("unitId", unitId); put("displayOrdinal", unitOrdinal); put("completed", number in entry.watchedEpisodes)
            put("updatedAt", if (preserveClocks) maxOf(old["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0, updatedAt) else updatedAt)
            resumes[unitOrdinal]?.second?.let { clock ->
                put("positionMs", if (preserveClocks) old["positionMs"] ?: JsonPrimitive(clock.positionMs) else JsonPrimitive(clock.positionMs))
                put("durationMs", if (preserveClocks) old["durationMs"] ?: JsonPrimitive(clock.durationMs) else JsonPrimitive(clock.durationMs))
            }
        })))
        put(legacyLocalRow("unit", entry.anilistId) {
            put("unitId", unitId); put("watched", number in entry.watchedEpisodes); put("unwatched", number in entry.unwatchedEpisodes)
            put("resumeKey", if (unitOrdinal in display) JsonPrimitive(unitOrdinal) else JsonNull)
        })
    }
    if (restoring) {
        // Retained newer clocks can already occupy display slots; cap their combined projection.
        while (true) {
            val excess = animeResumeRows(ref, offset = MAX_RESUME_POINTS)
            if (excess.isEmpty()) break
            excess.forEach { put(LocalEntity(it.collection, JsonObject(it.value + ("resumeKey" to JsonNull)))) }
        }
    }
    val history = historyAnnotation(entry, updatedAt)
    val oldPosition = entity(LocalCollection.ANIME_LOCAL, history.key)?.value?.get("position")
    put(if (oldPosition == null) history else LocalEntity(history.collection, JsonObject(history.value + ("position" to oldPosition))))
}
