package com.anilili.data.storage

import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaUnitRef
import com.anilili.data.privacy.IncognitoMode
import kotlinx.serialization.json.*

/** Prepared once per unit; apply inside the progress transaction, never as a second save. */
internal class SourceHistoryWrite internal constructor(val account: AccountScope, val ref: MediaRef, val unitId: String,
    private val title: String, private val isAdult: Boolean?, private val binding: LocalEntity?) {
    init { MediaUnitRef(ref.target, unitId) }

    fun requireMatches(profileId: String, target: MediaRef, unit: String) {
        require(account.profileId == profileId && ref.target == target.target && unitId == unit)
    }

    fun apply(transaction: MediaDatabase.Transaction) = with(transaction) {
        requireAccountScope(account)
        if (IncognitoMode.on) return@with
        val key = "${ref.kind}:${ref.mediaKey}"
        val previous = entity(LocalCollection.LIBRARY, key)?.value.orEmpty() - "poster"
        val now = System.currentTimeMillis()
        binding?.let { put(it) }
        put(LocalEntity(LocalCollection.LIBRARY, JsonObject(previous + buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref)); put("title", title)
            put("isAdult", isAdult?.let(::JsonPrimitive) ?: JsonNull)
            put("watchedAt", now); put("updatedAt", now); put("currentUnitId", unitId)
        })))
        Unit
    }
}
