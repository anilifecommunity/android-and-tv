package com.anilili.data.storage

import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.library.WatchedEntry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val WATCHED_UPLOAD_SETTING = Regex("watchedUpload-[0-9a-f]{64}")
private fun MediaDatabase.Transaction.watchedApprovalKey(target: LegacyTrackerTarget, entry: WatchedEntry): String {
    val account = accountScope()
    return "watchedUpload-" + trackerSessionKey("${account.profileId}:${account.binding?.scope ?: "guest"}:${target.service.name}:${target.identity}:" +
        storageJson.encodeToString(WatchedEntry.serializer(), entry))
}

/** A bounded explicit choice covers this exact local mark and login, never a future guest mark. */
internal fun MediaDatabase.Transaction.approveLocalWatchedUpload(account: AccountScope, target: LegacyTrackerTarget, expected: List<WatchedEntry>) {
    requireLocalMutation(); requireAccountScope(account)
    require(target.service.listService != null && expected.size in 1..40 && expected.all { it.anilistId > 0 })
    require(expected.map { it.anilistId }.distinct().size == expected.size)
    val current = legacyLibraryState().watched
    check(expected.all { it in current }) { "Local watched marks changed. Review the batch again." }
    expected.forEach { entry -> put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject {
        put("key", watchedApprovalKey(target, entry)); put("value", "approved")
    })) }
}

internal fun MediaDatabase.Transaction.approvedLocalWatched(target: LegacyTrackerTarget): List<WatchedEntry> =
    legacyLibraryState().watched.filter { it.anilistId > 0 && entity(LocalCollection.LOCAL_SETTING, watchedApprovalKey(target, it)) != null }

internal fun MediaDatabase.Transaction.settleApprovedLocalWatched(account: AccountScope, target: LegacyTrackerTarget, expected: List<WatchedEntry>): Set<Int> {
    requireLocalMutation(); requireAccountScope(account)
    val approved = expected.filter { entity(LocalCollection.LOCAL_SETTING, watchedApprovalKey(target, it)) != null }
    val settled = settleLegacyWatched(account, approved)
    approved.filter { it.anilistId in settled }.forEach { remove(LocalCollection.LOCAL_SETTING, watchedApprovalKey(target, it)) }
    return settled
}
