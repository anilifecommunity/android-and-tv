package com.anilili.data.extensions

import java.io.Closeable
import kotlinx.serialization.json.*

/** Interface alone grants no authority; the controller admits actual backend-bound snapshots. */
internal interface SourceCatalogFilters : Closeable {
    val generation: String
    val schema: SourceSettingsSchema
    val searchWithFiltersSupported: Boolean
    fun bind(owner: SourceResourceAuthority, verifyCurrent: suspend () -> Unit, onClose: () -> Unit)
    fun resources(): SourceResourceAuthority
    suspend fun validate()
    fun select(values: JsonObject, query: String): SourceCatalogFilterSelection
    suspend fun closeAndJoin()
}

internal class SourceCatalogFilterSelection internal constructor(val snapshot: SourceCatalogFilters, val values: JsonObject) {
    val fingerprint = extensionSha256(extensionCanonical(buildJsonArray { add(snapshot.generation); add(values) }))
    override fun toString() = "SourceCatalogFilterSelection"
}
