package com.anilili.data.storage

import com.anilili.data.model.legacyAndroidAnimeRef
import kotlinx.serialization.json.*

/** The caller publishes launcher removals only after this transaction commits. */
internal fun MediaDatabase.Transaction.removeLegacyHistory(
    account: AccountScope, ids: Set<Int>, dismissals: Map<Int, Int?> = emptyMap(),
): Set<Int> {
    requireLocalMutation(); requireAccountScope(account)
    require(ids.containsAll(dismissals.keys))
    require(dismissals.values.all { it == null || it >= 0 })
    val state = legacyLibraryState()
    val removed = state.history.map { it.anilistId }.filter { it in ids }.toSet()
    if (removed.isEmpty()) return emptySet()
    var lastPosition = state.dismissals.maxOfOrNull {
        requireNotNull(entity(LocalCollection.ANIME_LOCAL, "dismissal:${it.anilistId}")).value.getValue("position").jsonPrimitive.int
    } ?: -1
    val now = System.currentTimeMillis()
    for (id in removed) {
        val ref = legacyAndroidAnimeRef(id)
        val library = requireNotNull(entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}"))
        remove(LocalCollection.ANIME_LOCAL, "history:$id")
        put(LocalEntity(library.collection, JsonObject(library.value - "currentUnitId" + ("updatedAt" to JsonPrimitive(now)))))
        if (id in dismissals) {
            val existing = entity(LocalCollection.ANIME_LOCAL, "dismissal:$id")
            val position = existing?.value?.getValue("position") ?: run {
                check(lastPosition < Int.MAX_VALUE) { "Local dismissal order is full" }
                JsonPrimitive(++lastPosition)
            }
            put(legacyLocalRow("dismissal", id) {
                put("progressAtDismissal", dismissals[id]?.let(::JsonPrimitive) ?: JsonNull); put("position", position)
            })
        }
    }
    return removed
}
