package com.anilili.data.storage

import com.anilili.data.auth.trackerSessionKey
import kotlinx.serialization.json.*

internal val TRACKER_PROOF_SETTING = Regex("trackerAccount-[0-9a-f]{64}")
private fun proofKey(target: LegacyTrackerTarget) = "trackerAccount-" + trackerSessionKey("${target.service.name}:${target.identity}")

/** A private historical account fact, never a credential, login owner or portable identity. */
internal fun MediaDatabase.Transaction.verifiedTrackerAccount(target: LegacyTrackerTarget): String? =
    entity(LocalCollection.LOCAL_SETTING, proofKey(target))?.value?.get("value")?.jsonPrimitive?.contentOrNull

internal fun MediaDatabase.Transaction.recordVerifiedTrackerAccount(account: AccountScope, target: LegacyTrackerTarget, accountHash: String) {
    requireLocalMutation(); requireAccountScope(account)
    require(TRACKER_KEY_PATTERN.matches(accountHash))
    val previous = verifiedTrackerAccount(target)
    check(previous == null || previous == accountHash) { "The linked account identity changed. Reconnect before sending updates." }
    put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", proofKey(target)); put("value", accountHash) }))
}
