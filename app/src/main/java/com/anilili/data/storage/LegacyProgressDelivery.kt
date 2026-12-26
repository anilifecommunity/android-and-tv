package com.anilili.data.storage

import com.anilili.data.auth.AccountService
import com.anilili.data.settings.WATCHED_THRESHOLD_MIN_PERCENT
import com.anilili.data.settings.WATCHED_THRESHOLD_MAX_PERCENT
import java.util.UUID
import kotlinx.serialization.json.*

/** One existing secure owner's opaque login key; never a credential or a portable identity. */
internal enum class LegacyProgressService {
    ANILIST, MAL, SIMKL;
    val listService: AccountService? get() = when (this) {
        ANILIST -> AccountService.ANILIST
        MAL -> AccountService.MAL
        SIMKL -> null
    }
}

internal data class LegacyTrackerTarget(val service: LegacyProgressService, val identity: String) {
    constructor(service: AccountService, identity: String) : this(LegacyProgressService.valueOf(service.name), identity)
    init { require(TRACKER_KEY_PATTERN.matches(identity)) }
    override fun toString() = "LegacyTrackerTarget"
}

internal enum class LegacyProgressOrigin { LOCAL, REVIEW }

internal data class LegacyProgressEvent(val id: String, val animeId: Int, val unitId: String,
    val progress: Int, val totalEpisodes: Int?, val createdAt: Long, val origin: LegacyProgressOrigin = LegacyProgressOrigin.LOCAL)

internal enum class LegacyDeliveryState { PENDING, UNMAPPED, RECONNECT }

internal data class LegacyProgressDelivery(val event: LegacyProgressEvent, val target: LegacyTrackerTarget,
    val attempts: Int, val state: LegacyDeliveryState) {
    override fun toString() = "LegacyProgressDelivery"
}

/** Shared with the existing player policy; short clips and fractional specials are not episode counts. */
internal fun eligibleLegacyEpisodeProgress(episode: Double, positionMs: Long, durationMs: Long, thresholdPercent: Int): Boolean =
    episode.isFinite() && episode in 1.0..Int.MAX_VALUE.toDouble() && episode % 1.0 == 0.0 &&
        durationMs >= 60_000 && positionMs > 0 && positionMs.toDouble() / durationMs >=
        thresholdPercent.coerceIn(WATCHED_THRESHOLD_MIN_PERCENT, WATCHED_THRESHOLD_MAX_PERCENT) / 100.0

/** Called inside the SAME accepted completion transaction. No network or WorkManager here. */
internal fun MediaDatabase.Transaction.queueLegacyProgress(account: AccountScope, animeId: Int, unitId: String,
    progress: Int, totalEpisodes: Int?, targets: List<LegacyTrackerTarget>, origin: LegacyProgressOrigin = LegacyProgressOrigin.LOCAL): String? {
    requireLocalMutation(); requireAccountScope(account)
    if (targets.isEmpty()) return null
    require(animeId > 0 && progress > 0 && targets.size <= LegacyProgressService.entries.size && targets.distinctBy { it.service }.size == targets.size)
    val id = UUID.randomUUID().toString()
    put(legacyLocalRow("progress-event", animeId) {
        put("eventId", id); put("unitId", unitId); put("progress", progress)
        put("totalEpisodes", totalEpisodes?.let(::JsonPrimitive) ?: JsonNull); put("createdAt", System.currentTimeMillis())
        if (origin != LegacyProgressOrigin.LOCAL) put("origin", origin.name)
    })
    for (target in targets) put(legacyLocalRow("progress-delivery") {
        put("eventId", id); put("service", target.service.name); put("identity", target.identity)
        put("attempts", 0); put("state", LegacyDeliveryState.PENDING.name)
    })
    return id
}

private fun LocalEntity.progressEvent() = value.let {
    LegacyProgressEvent(it.getValue("eventId").jsonPrimitive.content, it.getValue("animeId").jsonPrimitive.int,
        it.getValue("unitId").jsonPrimitive.content, it.getValue("progress").jsonPrimitive.int,
        it.getValue("totalEpisodes").jsonPrimitive.intOrNull, it.getValue("createdAt").jsonPrimitive.long,
        it["origin"]?.jsonPrimitive?.content?.let(LegacyProgressOrigin::valueOf) ?: LegacyProgressOrigin.LOCAL)
}

internal fun MediaDatabase.Transaction.legacyProgressDelivery(eventId: String, target: LegacyTrackerTarget): LegacyProgressDelivery? {
    val row = entity(LocalCollection.ANIME_LOCAL, "progress-delivery:$eventId:${target.service.name}") ?: return null
    if (row.value.getValue("identity").jsonPrimitive.content != target.identity) return null
    val event = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "progress-event:$eventId")) { "Progress delivery lost its event" }.progressEvent()
    return LegacyProgressDelivery(event, target, row.value.getValue("attempts").jsonPrimitive.int,
        LegacyDeliveryState.valueOf(row.value.getValue("state").jsonPrimitive.content))
}

/** Matching targets only: a replacement login cannot borrow the old login's pending work. */
internal fun MediaDatabase.Transaction.pendingLegacyProgress(target: LegacyTrackerTarget, limit: Int = 40,
    includeBlocked: Boolean = false): List<LegacyProgressDelivery> {
    require(limit in 1..1000)
    val result = mutableListOf<LegacyProgressDelivery>()
    // WorkManager already owns retries. Fill the bounded scheduling window with new
    // events first so a page of failing requests cannot starve later completions.
    val retries = mutableListOf<LegacyProgressDelivery>()
    var after: String? = null
    while (result.size < limit) {
        val rows = animeLocalRoleRows("progress-delivery", after)
        for (row in rows) {
            if (row.value.getValue("service") == JsonPrimitive(target.service.name) &&
                row.value.getValue("identity") == JsonPrimitive(target.identity) &&
                (includeBlocked || row.value.getValue("state") == JsonPrimitive(LegacyDeliveryState.PENDING.name))) {
                val batch = if (!includeBlocked && row.value.getValue("attempts").jsonPrimitive.int > 0) retries else result
                if (batch.size < limit) batch += requireNotNull(legacyProgressDelivery(row.value.getValue("eventId").jsonPrimitive.content, target))
                if (result.size == limit) break
            }
        }
        if (rows.size < 1000) break
        after = rows.last().key
    }
    return (result + retries.take(limit - result.size)).sortedWith(compareBy({ it.event.createdAt }, { it.event.id }))
}

/** A target ACK is independent; the source event survives until every target is acknowledged. */
internal fun MediaDatabase.Transaction.acknowledgeLegacyProgress(account: AccountScope, delivery: LegacyProgressDelivery): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val current = legacyProgressDelivery(delivery.event.id, delivery.target) ?: return false
    if (current != delivery) return false
    remove(LocalCollection.ANIME_LOCAL, "progress-delivery:${delivery.event.id}:${delivery.target.service.name}")
    val outstanding = LegacyProgressService.entries.any { entity(LocalCollection.ANIME_LOCAL, "progress-delivery:${delivery.event.id}:${it.name}") != null }
    if (!outstanding) remove(LocalCollection.ANIME_LOCAL, "progress-event:${delivery.event.id}")
    return true
}

internal fun MediaDatabase.Transaction.retryLegacyProgress(account: AccountScope, delivery: LegacyProgressDelivery,
    state: LegacyDeliveryState = LegacyDeliveryState.PENDING): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    if (legacyProgressDelivery(delivery.event.id, delivery.target) != delivery) return false
    val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "progress-delivery:${delivery.event.id}:${delivery.target.service.name}"))
    put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
        put("attempts", (delivery.attempts.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()); put("state", state.name)
    })))
    return true
}

/** Explicitly reviewed reconnect stays on the same source event and cannot switch services. */
internal fun MediaDatabase.Transaction.reassignLegacyProgress(account: AccountScope, expected: LegacyProgressDelivery,
    target: LegacyTrackerTarget): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    require(target.service == expected.target.service)
    if (legacyProgressDelivery(expected.event.id, expected.target) != expected) return false
    val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "progress-delivery:${expected.event.id}:${target.service.name}"))
    put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
        put("identity", target.identity); put("state", LegacyDeliveryState.PENDING.name)
        put("attempts", (expected.attempts.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    })))
    return true
}

/** Capture exact events so a correction cannot supersede playback that happens during the request. */
internal fun MediaDatabase.Transaction.progressForTitle(
    target: LegacyTrackerTarget, animeId: Int, unitId: String? = null,
): List<LegacyProgressDelivery> {
    val matches = mutableListOf<LegacyProgressDelivery>()
    var after: String? = null
    while (true) {
        val rows = animeLocalRoleRows("progress-delivery", after)
        for (row in rows) {
            if (row.value.getValue("service") != JsonPrimitive(target.service.name) ||
                row.value.getValue("identity") != JsonPrimitive(target.identity)) continue
            val delivery = requireNotNull(legacyProgressDelivery(row.value.getValue("eventId").jsonPrimitive.content, target))
            if (delivery.event.animeId == animeId && (unitId == null || delivery.event.unitId == unitId)) matches += delivery
        }
        if (rows.size < 1000) break
        after = rows.last().key
    }
    return matches
}

/** A newer explicit account move supersedes older automatic completion for this target only. */
internal fun MediaDatabase.Transaction.cancelLegacyProgress(account: AccountScope, target: LegacyTrackerTarget, animeId: Int, unitId: String? = null) {
    requireLocalMutation(); requireAccountScope(account)
    progressForTitle(target, animeId, unitId).forEach { acknowledgeLegacyProgress(account, it) }
}
