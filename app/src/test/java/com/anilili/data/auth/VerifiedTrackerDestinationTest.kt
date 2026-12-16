package com.anilili.data.auth

import com.anilili.data.storage.LegacyProgressService
import com.anilili.data.storage.LegacyTrackerTarget
import org.junit.Assert.*
import org.junit.Test

class VerifiedTrackerDestinationTest {
    @Test fun currentRecipientCheckExpiresAndCannotSurviveItsLoginBeingReplaced() {
        var elapsed = 100L; var current = true
        val destination = VerifiedTrackerDestination(LegacyTrackerTarget(LegacyProgressService.SIMKL, "a".repeat(64)),
            "b".repeat(64), "Fixture account (#42)", { check(current) }, { elapsed })
        destination.requireCurrent(); assertEquals("VerifiedTrackerDestination", destination.toString())
        current = false
        try { destination.requireCurrent(); fail("Replaced login retained approval") } catch (_: IllegalStateException) {}
        current = true; elapsed += 120_001
        try { destination.requireCurrent(); fail("Expired account confirmation survived") } catch (_: IllegalStateException) {}
    }
}
