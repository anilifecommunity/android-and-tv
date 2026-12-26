package com.anilili.data.storage

import com.anilili.data.library.CustomListOps
import com.anilili.data.library.editableListRows
import com.anilili.data.library.listKey
import kotlinx.serialization.json.*

/** Device-local identity fence, never a credential or a portable backup/sync record. */
internal fun MediaDatabase.Transaction.synchronizeLegacyTrackerOwner(account: AccountScope, identity: String,
    retainOriginalSnapshot: Boolean = false, requeueDeviceLists: Boolean = true): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val next = legacyLocalRow("tracker-owner") { put("identity", identity) }
    val previous = entity(LocalCollection.ANIME_LOCAL, next.key)
    if (previous == next) return false
    // Only the first rich import can establish ownership from the original profile's snapshot.
    // An already-imported database with no owner cannot safely borrow the next login's identity.
    if (previous != null || !retainOriginalSnapshot) clearLegacyTrackerState(account, requeueDeviceLists)
    put(next)
    return true
}

/** Provider tokens/transient views and launcher effects remain with the caller after commit. */
internal fun MediaDatabase.Transaction.clearLegacyTrackerState(account: AccountScope, requeueDeviceLists: Boolean = true): Boolean {
    requireLocalMutation(); requireAccountScope(account)
    val state = legacyLibraryState()
    var changed = replaceLegacyRemoteCache(account, emptyList(), emptyList())
    state.dismissals.forEach { if (remove(LocalCollection.ANIME_LOCAL, "dismissal:${it.anilistId}")) changed = true }
    state.pendingSavedSync.forEach { if (remove(LocalCollection.ANIME_LOCAL, "pending:$it")) changed = true }
    val seeded = state.history.filter { it.fromRemote }.map { it.anilistId }.toSet()
    if (seeded.isNotEmpty() && removeLegacyHistory(account, seeded).isNotEmpty()) changed = true
    // These lists predate this login. Keep local membership separate from outbound
    // operations until it appears on the account or the user removes it here.
    val parents = editableListRows().associateBy { listKey(it.value.getValue("name").jsonPrimitive.content) }
    for (list in state.customLists) {
        val parent = parents[listKey(list.name)] ?: continue
        val key = deviceListKey(parent.key)
        if (requeueDeviceLists) {
            if (remove(LocalCollection.LOCAL_SETTING, key)) changed = true
        } else if (put(deviceListSetting(key, list.entries.map { it.anilistId }))) changed = true
    }
    var ops = CustomListOps()
    if (requeueDeviceLists) state.customLists.forEach { list ->
        ops = ops.created(list.name)
        list.entries.filter { it.anilistId > 0 }.forEach { ops = ops.added(list.name, it.anilistId) }
    }
    if (ops != state.customListOps) { writeListOps(state.customListOps, ops); changed = true }
    return changed
}

internal fun deviceListSetting(key: String, ids: Collection<Int>) =
    LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject {
        put("key", key)
        put("value", JsonArray(ids.map(::JsonPrimitive)))
    })
