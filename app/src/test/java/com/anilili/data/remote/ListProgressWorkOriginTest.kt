package com.anilili.data.remote

import org.junit.Assert.*
import org.junit.Test

class ListProgressWorkOriginTest {
    private val identity = "a".repeat(64)

    @Test fun workRetainsItsProfileAndLoginAcrossRestartButCannotFollowAReplacement() {
        assertTrue(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", identity, "default", "ANILIST", identity))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", identity, "other", "ANILIST", identity))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", identity, "default", "MAL", identity))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", identity, "default", "ANILIST", "b".repeat(64)))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", identity, "default", null, null))
    }

    @Test fun unscopedLegacyAndMalformedWorkCannotBorrowTheCurrentAccount() {
        assertFalse(ListProgressSyncWorker.matchesOrigin(null, null, null, "default", "ANILIST", identity))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", null, "default", "ANILIST", identity))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "ANILIST", "raw-token", "default", "ANILIST", "raw-token"))
        assertFalse(ListProgressSyncWorker.matchesOrigin("default", "OTHER", identity, "default", "OTHER", identity))
    }
}
