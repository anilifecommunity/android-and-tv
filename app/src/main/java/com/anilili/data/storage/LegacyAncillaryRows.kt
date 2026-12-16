package com.anilili.data.storage

import com.anilili.data.library.*
import kotlinx.serialization.json.*

internal fun legacyAncillaryRows(snapshot: LegacyMediaSnapshot): List<LocalEntity> = buildList {
    snapshot.rows<RemoteListStatus>("remote_statuses").forEachIndexed { index, row ->
        add(legacyLocalRow("remote-status", row.anilistId) { put("status", row.status); put("position", index) })
    }
    snapshot.rows<RemoteListScore>("remote_scores").forEachIndexed { index, row ->
        add(legacyLocalRow("remote-score", row.anilistId) { put("score", row.score); put("position", index) })
    }
    snapshot.rows<Int>("pending_saved_sync").forEachIndexed { index, id ->
        add(legacyLocalRow("pending", id) { put("position", index) })
    }
    snapshot.sections["dismissed_remote_history"]?.let { raw ->
        legacyJson.parseToJsonElement(raw).jsonArray.forEachIndexed { index, item ->
            val row = if (item is JsonObject) legacyJson.decodeFromJsonElement<DismissedRemoteRow>(item)
                else DismissedRemoteRow(requireNotNull(item.jsonPrimitive.intOrNull))
            add(legacyLocalRow("dismissal", row.anilistId) {
                put("progressAtDismissal", row.progressAtDismissal?.let(::JsonPrimitive) ?: JsonNull); put("position", index)
            })
        }
    }
    val ops = snapshot.sections["custom_list_ops"]?.let { legacyJson.decodeFromString<CustomListOps>(it) } ?: CustomListOps()
    addAll(legacyCustomListOpRows(ops))
    snapshot.sections["watch_activity_days"]?.let { raw ->
        for ((key, count) in legacyJson.parseToJsonElement(raw).jsonObject) {
            val day = requireNotNull(key.toLongOrNull())
            add(legacyLocalRow("activity") { put("day", day); put("count", count) })
        }
    }
    require(map { it.key }.distinct().size == size) { "Duplicate local anime records" }
}

internal fun legacyCustomListOpRows(ops: CustomListOps): List<LocalEntity> = buildList {
    for ((role, names) in listOf("list-create" to ops.creates, "list-delete" to ops.deletes)) {
        names.forEachIndexed { index, name -> add(legacyLocalRow(role) { put("name", name); put("position", index) }) }
    }
    for ((role, lists) in listOf("list-add" to ops.adds, "list-remove" to ops.removes)) {
        var position = 0
        for ((name, ids) in lists) for (id in ids) {
            add(legacyLocalRow(role, id) { put("name", name); put("position", position++) })
        }
    }
    require(map { it.key }.distinct().size == size) { "Duplicate local anime records" }
}
