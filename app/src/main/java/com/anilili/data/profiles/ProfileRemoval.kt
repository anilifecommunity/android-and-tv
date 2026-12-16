package com.anilili.data.profiles

import com.anilili.data.storage.profileStorageAccount
import com.anilili.data.storage.validateLocalId
import kotlinx.serialization.Serializable

/** Stored in the existing profile registry until files and every recorded native scope are gone. */
@Serializable
internal data class PendingProfileRemoval(val id: String, val scopes: Set<String>) {
    init {
        validateLocalId(id)
        require(id != "." && id != ".." && "guest" in scopes)
        scopes.forEach { profileStorageAccount(id, it) }
    }
}

/** Lifecycle IO from the current owners; injection lets interruption tests use the same journal. */
internal class ProfileRemovalWork(
    val scopes: suspend (String) -> Set<String>,
    val removeFiles: suspend (String, Set<String>) -> Unit,
    val purgeRecords: suspend (String, Set<String>) -> Unit,
)
