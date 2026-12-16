package com.anilili.data.storage

import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.model.MediaTarget
import kotlinx.serialization.json.*

/** Device-local resume authority captured before loading a title's position. Never portable. */
internal class PhysicalProgressOrigin(val account: AccountScope, val generation: Long) {
    init { require(generation >= 0) }
    override fun toString() = "PhysicalProgressOrigin"
}

internal val PHYSICAL_PROGRESS_SETTING = Regex("physical(?:Generation|Floor)-[0-9a-f]{64}")
internal class StalePhysicalProgressException : StaleAccountScopeException()
private fun AccountScope.key() = "${profileId}:${binding?.scope ?: "guest"}"
private fun generationKey(account: AccountScope) = "physicalGeneration-" + trackerSessionKey(account.key())
private fun floorKey(account: AccountScope, target: MediaTarget) =
    "physicalFloor-" + trackerSessionKey("${account.key()}:${target.kind.name}:${target.mediaKey}")

private fun MediaDatabase.Transaction.number(key: String): Long =
    entity(LocalCollection.LOCAL_SETTING, key)?.value?.get("value")?.jsonPrimitive?.content?.toLong() ?: 0L

internal fun MediaDatabase.Transaction.physicalProgressOrigin(): PhysicalProgressOrigin =
    accountScope().let { PhysicalProgressOrigin(it, number(generationKey(it))) }

/** Target-specific validation happens in the SAME transaction as the clock/history write. */
internal fun MediaDatabase.Transaction.requirePhysicalProgress(origin: PhysicalProgressOrigin?, target: MediaTarget) {
    val account = accountScope()
    if (origin != null && (origin.account != account || origin.generation > number(generationKey(account))) ||
        number(floorKey(account, target)) > (origin?.generation ?: 0L)) throw StalePhysicalProgressException()
}

/** Called only from the accepted media restore; unrelated open titles retain their clock authority. */
internal fun MediaDatabase.Transaction.adoptPhysicalProgress(targets: Set<MediaTarget>) {
    requireLocalMutation()
    if (targets.isEmpty()) return
    val account = accountScope()
    val previous = number(generationKey(account))
    check(previous < Long.MAX_VALUE) { "Restore generation exhausted" }
    val generation = previous + 1
    for (key in listOf(generationKey(account)) + targets.map { floorKey(account, it) })
        put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", key); put("value", generation.toString()) }))
    physicalRestoreChanged = true
}
