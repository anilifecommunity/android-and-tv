package com.anilili.ui.sources

import com.anilili.data.extensions.ExtensionRepositoryTrust
import org.junit.Assert.*
import org.junit.Test

class RepositoryTrustEditTest {
    private val previous = ExtensionRepositoryTrust("fixture", "https://repository.example/extensions/",
        mapOf("old" to "a".repeat(64)), setOf("retired"))

    @Test fun addingAKeyRetainsIndependentOriginOldKeysAndIrreversibleRevocations() {
        val approved = approvedRepositoryTrust(previous, "new", "B".repeat(64), setOf("retired", "old"))
        assertEquals(previous.baseUrl, approved.baseUrl)
        assertEquals(previous.repositoryId, approved.repositoryId)
        assertEquals(mapOf("old" to "a".repeat(64), "new" to "b".repeat(64)), approved.publicKeys)
        assertEquals(setOf("retired", "old"), approved.revokedKeyIds)
        assertEquals(previous, approvedRepositoryTrust(previous, "", "", previous.revokedKeyIds))
    }

    @Test fun invalidKeysAndAttemptsToReplaceOrUnrevokeExistingApprovalFail() {
        for ((id, key, revoked) in listOf(
            Triple("old", "b".repeat(64), previous.revokedKeyIds), Triple("new", "a".repeat(65), previous.revokedKeyIds),
            Triple("", "a".repeat(64), previous.revokedKeyIds), Triple("bad id", "a".repeat(64), previous.revokedKeyIds),
            Triple("", "", emptySet<String>()), Triple("", "", (0 until 65).map { "key-$it" }.toSet() + "retired"))) {
            try { approvedRepositoryTrust(previous, id, key, revoked); fail("Unsafe trust edit accepted") } catch (_: IllegalArgumentException) { }
        }
    }
}
