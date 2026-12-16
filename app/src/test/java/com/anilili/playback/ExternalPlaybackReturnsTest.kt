package com.anilili.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPlaybackReturnsTest {
    @Test fun callbacksCannotAttachToAReplacementHandoffOrUnknownLegacySession() {
        val old = ExternalPlaybackSession(21, 1.0, launchId = "old")
        val replacement = old.copy(episodeNumber = 2.0, launchId = "new")
        assertTrue(externalCallbackMatches("old", null, old))
        assertFalse(externalCallbackMatches("old", null, replacement))
        assertFalse(externalCallbackMatches("old", null, null))
        assertFalse(externalCallbackMatches(null, null, old))
        val legacy = old.copy(launchId = null)
        assertTrue(externalCallbackMatches(null, legacy, legacy))
        assertFalse(externalCallbackMatches(null, legacy, legacy.copy(episodeNumber = 3.0)))
        assertFalse(externalCallbackMatches(null, legacy, replacement))
    }

    @Test fun explicitLaunchRetainsTheScreenPhysicalOwnerButUsesOnlyTheCurrentTracker() {
        val account = com.anilili.data.storage.AccountScope("one", null)
        fun ticket(key: String, generation: Long) = com.anilili.data.library.LibraryWriteTicket("one", 2, account,
            com.anilili.data.auth.TrackerSession(com.anilili.data.auth.AccountService.ANILIST, key, 1),
            com.anilili.data.storage.PhysicalProgressOrigin(account, generation))
        val origin = externalPlaybackOrigin(ticket("old", 1))
        val current = ticket("new", 4)
        assertNull(externalPlaybackReturnTicket(origin, current))
        val launch = requireNotNull(externalPlaybackLaunchTicket(origin, current))
        assertEquals(current.tracker, launch.tracker)
        assertEquals(1L, launch.physical!!.generation)
        assertNull(externalPlaybackLaunchTicket(origin.copy(profileId = "two"), current))
        assertNull(externalPlaybackLaunchTicket(origin.copy(cloudKey = "changed"), current))
        assertNull(externalPlaybackLaunchTicket(origin.copy(physicalGeneration = null), current))
    }

    @Test fun coldReturnsKeepTheirLaunchGenerationAndUnknownHistoricalEpochsRemainUnassigned() {
        val account = com.anilili.data.storage.AccountScope("one", null)
        fun ticket(epoch: Long) = com.anilili.data.library.LibraryWriteTicket("one", 2, account, null,
            com.anilili.data.storage.PhysicalProgressOrigin(account, epoch))
        val launch = externalPlaybackOrigin(ticket(1))
        val json = kotlinx.serialization.json.Json
        val persisted = json.decodeFromString(ExternalPlaybackOrigin.serializer(), json.encodeToString(ExternalPlaybackOrigin.serializer(), launch))
        val returned = requireNotNull(externalPlaybackReturnTicket(persisted, ticket(4)))
        assertEquals(1L, returned.physical!!.generation)
        assertNull(externalPlaybackReturnTicket(persisted.copy(physicalGeneration = null), ticket(4)))
        assertNull(externalPlaybackReturnTicket(persisted.copy(profileId = "another"), ticket(4)))
    }
    @org.junit.Test fun savedOriginsSeparatePhysicalProfileCloudBindingAndTrackerIdentity() {
        fun origin(profile: String, binding: com.anilili.data.storage.CloudBinding?, tracker: String?) =
            externalPlaybackOrigin(com.anilili.data.library.LibraryWriteTicket(profile, 1,
                com.anilili.data.storage.AccountScope(profile, binding), tracker?.let {
                    com.anilili.data.auth.TrackerSession(com.anilili.data.auth.AccountService.ANILIST, it, 1)
                }))
        val before = origin("one", null, "opaque-one")
        org.junit.Assert.assertNotEquals(before, origin("two", null, "opaque-one"))
        org.junit.Assert.assertNotEquals(before, origin("one", null, "opaque-two"))
        org.junit.Assert.assertNotEquals(before, origin("one", com.anilili.data.storage.CloudBinding("account", "remote"), "opaque-one"))
        val saved = ExternalPlaybackSession(21, 2.0, origin = before)
        val json = kotlinx.serialization.json.Json
        org.junit.Assert.assertEquals(saved, json.decodeFromString(ExternalPlaybackSession.serializer(),
            json.encodeToString(ExternalPlaybackSession.serializer(), saved)))
        org.junit.Assert.assertNull(json.decodeFromString(ExternalPlaybackSession.serializer(),
            """{"anilistId":21,"episodeNumber":2.0}""").origin)
    }
    private val session = ExternalPlaybackSession(anilistId = 21, episodeNumber = 5.0, durationMsHint = 1_440_000L)

    @Test
    fun `a position past the threshold counts as watched`() {
        val outcome = externalPlaybackOutcome(session, 1_300_000L, 1_420_000L, completed = false, thresholdPercent = 85)
        assertEquals(ExternalPlaybackOutcome(1_300_000L, 1_420_000L, watched = true), outcome)
    }

    @Test
    fun `stopping early records the position without marking the episode`() {
        val outcome = externalPlaybackOutcome(session, 600_000L, 1_420_000L, completed = false, thresholdPercent = 85)
        assertFalse(outcome!!.watched)
        assertEquals(600_000L, outcome.positionMs)
    }

    @Test
    fun `a player that reports a position alone is judged against the measured length`() {
        val outcome = externalPlaybackOutcome(session, 1_400_000L, null, completed = false, thresholdPercent = 85)
        assertEquals(1_440_000L, outcome!!.durationMs)
        assertTrue(outcome.watched)
    }

    @Test
    fun `running out of episode is watched even with no position`() {
        val outcome = externalPlaybackOutcome(session, null, null, completed = true, thresholdPercent = 85)
        assertEquals(ExternalPlaybackOutcome(1_440_000L, 1_440_000L, watched = true), outcome)
        val unmeasured = externalPlaybackOutcome(session.copy(durationMsHint = 0L), null, null, true, 85)
        assertTrue(unmeasured!!.watched)
    }

    @Test
    fun `nothing to judge without a position or a length`() {
        assertNull(externalPlaybackOutcome(session, null, 1_420_000L, completed = false, thresholdPercent = 85))
        assertNull(externalPlaybackOutcome(session.copy(durationMsHint = 0L), 900_000L, null, false, 85))
    }

    @Test
    fun `a half episode is never counted`() {
        val half = session.copy(episodeNumber = 5.5)
        assertFalse(externalPlaybackOutcome(half, 1_400_000L, 1_420_000L, false, 85)!!.watched)
    }
}
