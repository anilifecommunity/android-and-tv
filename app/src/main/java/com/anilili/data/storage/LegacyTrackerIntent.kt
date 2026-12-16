package com.anilili.data.storage

import java.util.UUID
import kotlinx.serialization.json.*

internal enum class LegacyIntentState { PREPARED, PENDING, UNMAPPED, RECONNECT, REJECTED }

/** Explicit saves/status/removal only. Eligible episode completion uses the shared source event. */
internal data class LegacyTrackerIntent(val id: String, val animeId: Int, val target: LegacyTrackerTarget,
    val operation: String, val value: String, val createdAt: Long, val attempts: Int, val state: LegacyIntentState) {
    override fun toString() = "LegacyTrackerIntent"
}

internal fun validTrackerIntent(operation: String, value: String): Boolean = when (operation) {
    "saved" -> value == "true" || value == "false"
    "status" -> value in setOf("CURRENT", "REPEATING", "PLANNING", "PAUSED", "DROPPED", "COMPLETED")
    "remove" -> value.isEmpty()
    else -> false
}

internal fun LocalEntity.trackerIntent(): LegacyTrackerIntent = value.let {
    LegacyTrackerIntent(it.getValue("intentId").jsonPrimitive.content, it.getValue("animeId").jsonPrimitive.int,
        LegacyTrackerTarget(LegacyProgressService.valueOf(it.getValue("service").jsonPrimitive.content), it.getValue("identity").jsonPrimitive.content),
        it.getValue("operation").jsonPrimitive.content, it.getValue("value").jsonPrimitive.content,
        it.getValue("createdAt").jsonPrimitive.long, it.getValue("attempts").jsonPrimitive.int,
        LegacyIntentState.valueOf(it.getValue("state").jsonPrimitive.content))
}

internal fun MediaDatabase.Transaction.legacyTrackerIntent(id: String, target: LegacyTrackerTarget): LegacyTrackerIntent? =
    entity(LocalCollection.ANIME_LOCAL, "tracker-intent:$id")?.trackerIntent()?.takeIf { it.target == target }

internal fun MediaDatabase.Transaction.pendingLegacyTrackerIntents(target: LegacyTrackerTarget, limit: Int = 40,
    includeBlocked: Boolean = false): List<LegacyTrackerIntent> {
    require(limit in 1..1000)
    val result = mutableListOf<LegacyTrackerIntent>()
    var after: String? = null
    while (result.size < limit) {
        val page = animeLocalRoleRows("tracker-intent", after)
        for (row in page) {
            val intent = row.trackerIntent()
            if (intent.target == target && (includeBlocked || intent.state == LegacyIntentState.PENDING)) {
                result += intent
                if (result.size == limit) break
            }
        }
        if (page.size < 1000) break
        after = page.last().key
    }
    return result.sortedWith(compareBy({ it.createdAt }, { it.id }))
}

/** An accepted local choice and its delivery intent share the caller's existing transaction. */
internal fun MediaDatabase.Transaction.queueLegacyTrackerIntent(account: AccountScope, animeId: Int,
    target: LegacyTrackerTarget, operation: String, value: String, prepared: Boolean = false): LegacyTrackerIntent {
    requireLocalMutation(); requireAccountScope(account)
    require(animeId > 0 && validTrackerIntent(operation, value))
    var after: String? = null
    while (true) {
        val page = animeLocalRoleRows("tracker-intent", after)
        for (row in page) {
            val old = row.trackerIntent()
            if (old.target == target && old.animeId == animeId &&
                (operation == "remove" || old.operation == operation || old.operation == "remove")) remove(row.collection, row.key)
        }
        if (page.size < 1000) break
        after = page.last().key
    }
    val row = legacyLocalRow("tracker-intent", animeId) {
        put("intentId", UUID.randomUUID().toString()); put("service", target.service.name); put("identity", target.identity)
        put("operation", operation); put("value", value); put("createdAt", System.currentTimeMillis())
        put("attempts", 0); put("state", if (prepared) LegacyIntentState.PREPARED.name else LegacyIntentState.PENDING.name)
    }
    put(row)
    return row.trackerIntent()
}

internal fun MediaDatabase.Transaction.changeLegacyTrackerIntent(account: AccountScope, expected: LegacyTrackerIntent,
    state: LegacyIntentState?, attempt: Boolean = false): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    if (legacyTrackerIntent(expected.id, expected.target) != expected) return false
    val key = "tracker-intent:${expected.id}"
    if (state == null) return remove(LocalCollection.ANIME_LOCAL, key)
    val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, key))
    return put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
        put("state", state.name)
        put("attempts", if (attempt) (expected.attempts.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else expected.attempts)
    })))
}

internal fun MediaDatabase.Transaction.reassignLegacyTrackerIntent(account: AccountScope, expected: LegacyTrackerIntent,
    target: LegacyTrackerTarget): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    require(target.service == expected.target.service)
    if (legacyTrackerIntent(expected.id, expected.target) != expected) return false
    val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "tracker-intent:${expected.id}"))
    put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
        put("identity", target.identity); put("state", LegacyIntentState.PENDING.name)
        put("attempts", (expected.attempts.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    })))
    return true
}
