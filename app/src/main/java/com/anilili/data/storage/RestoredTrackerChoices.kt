package com.anilili.data.storage

import com.anilili.data.backup.PreparedMediaRestore
import kotlinx.serialization.json.*

/** Supersede only titles explicitly adopted by the reviewed restore, inside its media transaction. */
internal fun MediaDatabase.Transaction.cancelRestoredTrackerChoices(plan: PreparedMediaRestore) {
    requireLocalMutation(); requireAccountScope(plan.account)
    for (role in listOf("progress-event", "tracker-intent", "pending", "list-add", "list-remove")) {
        var after: String? = null
        while (true) {
            val rows = animeLocalRoleRows(role, after)
            for (row in rows) if (row.ref?.target in plan.adoptedTitles) {
                if (role == "progress-event") {
                    val eventId = row.value.getValue("eventId").jsonPrimitive.content
                    for (service in LegacyProgressService.entries)
                        entity(LocalCollection.ANIME_LOCAL, "progress-delivery:$eventId:${service.name}")?.let {
                            remove(it.collection, it.key)
                        }
                }
                remove(row.collection, row.key)
            }
            if (rows.size < 1000) break
            after = rows.last().key
        }
    }
}

/** Final settings and a confirmed intended login must authorize this call; no automatic Simkl import. */
internal fun MediaDatabase.Transaction.queueRestoredTrackerChoices(account: AccountScope, plan: PreparedMediaRestore, savedSync: Boolean) {
    requireLocalMutation(); requireAccountScope(account); require(account == plan.account)
    if (savedSync) queueLegacySavedDelivery(account, plan.savedChoices)
    val state = legacyLibraryState()
    var ops = state.customListOps
    for (id in plan.createdLists) {
        val current = entity(LocalCollection.LIST, id) ?: continue
        ops = ops.created(current.value.getValue("name").jsonPrimitive.content)
    }
    for ((parentId, id) in plan.listChoices) {
        val ref = com.anilili.data.model.legacyAndroidAnimeRef(id)
        if (entity(LocalCollection.LIST_MEMBER, "$parentId:${ref.kind}:${ref.mediaKey}") == null) continue
        val parent = entity(LocalCollection.LIST, parentId) ?: continue
        ops = ops.added(parent.value.getValue("name").jsonPrimitive.content, id)
    }
    if (ops != state.customListOps) writeListOps(state.customListOps, ops)
}
