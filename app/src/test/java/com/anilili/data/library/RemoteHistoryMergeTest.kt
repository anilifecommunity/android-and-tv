package com.anilili.data.library

import com.anilili.data.model.*
import org.junit.Assert.*
import org.junit.Test

class RemoteHistoryMergeTest {
    private fun local(id: Int, episode: Double = 3.0) = HistoryEntry(id, "Local $id", "local-cover", episode,
        episodeTitle = "Local episode", provider = "chosen", category = "sub", positionMs = 30, durationMs = 1000, updatedAt = 10)
    private fun remote(id: Int, progress: Int = 3, status: String = "CURRENT", date: Long = 20, total: Int? = 12) =
        MediaListEntry(progress = progress, status = status, updatedAt = date,
            media = Media(id, title = MediaTitle(english = "Remote $id"), coverImage = CoverImage(large = "remote-cover"), episodes = total))

    @Test fun currentRowsSeedWithAccountDatesAndPreferenceWhileFinishedAndAbsentMediaDoNot() {
        val entries = listOf(remote(1), remote(2, status = "REPEATING"), remote(3, status = "COMPLETED"), remote(4, status = "PAUSED"),
            remote(5, progress = 12), remote(6).copy(media = null))
        val result = reconcileRemoteHistory(emptyList(), emptyList(), entries, preferDub = true)
        assertEquals(listOf(1, 2), result.history.map { it.anilistId })
        for (row in result.history) {
            assertEquals(4.0, row.episodeNumber, 0.0); assertEquals(20_000L, row.updatedAt)
            assertEquals(AUTO_PROVIDER, row.provider); assertEquals("dub", row.category); assertTrue(row.fromRemote)
            assertEquals(setOf(1.0, 2.0, 3.0), row.watchedEpisodes); assertEquals(0L, row.positionMs)
            assertEquals("remote-cover", row.cover)
        }
        assertTrue(result.finishedElsewhere.isEmpty()); assertTrue(result.reconciled.isEmpty())
    }

    @Test fun localAdvanceUsesTheSharedRuleKeepsChosenMetadataAndFutureFractionalClocks() {
        val original = local(21).copy(resumePoints = mapOf("4.5" to EpisodeResume(45, 100), "9" to EpisodeResume(900, 1000), "10.5" to EpisodeResume(105, 1000)))
        val ahead = local(22, 12.0).copy(watchedEpisodes = (1..11).map(Int::toDouble).toSet())
        val untouched = local(23)
        val obsoleteSeed = local(24).copy(fromRemote = true)
        val input = listOf(original, ahead, untouched, obsoleteSeed)
        val result = reconcileRemoteHistory(input, emptyList(), listOf(remote(21, 8), remote(22, 8)), false)
        val updated = result.history.first { it.anilistId == 21 }
        assertEquals(9.0, updated.episodeNumber, 0.0); assertEquals(900L, updated.positionMs); assertEquals(1000L, updated.durationMs)
        assertEquals(20_000L, updated.updatedAt); assertNull(updated.episodeTitle)
        assertEquals(original.title, updated.title); assertEquals(original.cover, updated.cover); assertEquals("chosen", updated.provider)
        assertEquals("sub", updated.category); assertFalse(updated.fromRemote)
        assertEquals(setOf("9", "10.5"), updated.resumePoints.keys)
        assertEquals((1..8).map(Int::toDouble).toSet(), updated.watchedEpisodes)
        assertEquals(ahead, result.history.first { it.anilistId == 22 }); assertTrue(result.history.contains(untouched))
        assertFalse(result.history.any { it.anilistId == 24 }); assertEquals(listOf(original to updated), result.reconciled)
        assertEquals(setOf("4.5", "9", "10.5"), original.resumePoints.keys); assertEquals(3.0, input.first().episodeNumber, 0.0)
    }

    @Test fun finishedLeftoversAndActualMovesDisappearButRewatchesAndUnknownDeletionsRemain() {
        val finished = local(1, 12.0).copy(watchedEpisodes = setOf(12.0))
        val rewatch = local(2, 2.0).copy(watchedEpisodes = setOf(1.0))
        val unwatchedFinal = local(3, 12.0)
        val moved = local(4)
        val absent = local(5)
        val result = reconcileRemoteHistory(listOf(finished, rewatch, unwatchedFinal, moved, absent), emptyList(),
            listOf(remote(1, 12, "COMPLETED"), remote(2, 12, "COMPLETED"), remote(3, 12, "COMPLETED"), remote(4, 3, "PAUSED")),
            false, movedOffWatching = setOf(4))
        assertEquals(listOf(1, 4), result.finishedElsewhere)
        assertEquals(listOf(rewatch, unwatchedFinal, absent), result.history)
        assertTrue(result.dismissals.isEmpty()); assertTrue(result.remoteProgress.isEmpty())
    }

    @Test fun dismissalsAdoptOldBaselinesAndLapseOnForwardOrRewatchMovementOnly() {
        val dismissed = listOf(DismissedRemoteRow(1), DismissedRemoteRow(2, 3), DismissedRemoteRow(3, 5), DismissedRemoteRow(4, 1), DismissedRemoteRow(9, 8))
        val result = reconcileRemoteHistory(emptyList(), dismissed, listOf(remote(1), remote(2), remote(3, 2), remote(4, 2)), false)
        assertEquals(listOf(DismissedRemoteRow(1, 3), DismissedRemoteRow(2, 3), DismissedRemoteRow(9, 8)), result.dismissals)
        assertEquals(setOf(3, 4), result.history.map { it.anilistId }.toSet())
        assertEquals(mapOf(1 to 3, 2 to 3, 3 to 2, 4 to 2), result.remoteProgress)
        assertEquals(null, dismissed.first().progressAtDismissal)
    }

    @Test fun duplicateAccountRowsShareOneHistorySlotAndTheNewestDateWinsBeforeTheCap() {
        val entries = (1..101).map { remote(it, date = it.toLong()) } + remote(1, date = 1000) + remote(1, date = 0)
        val result = reconcileRemoteHistory(emptyList(), emptyList(), entries, false)
        assertEquals(100, result.history.size); assertEquals(100, result.history.map { it.anilistId }.distinct().size)
        assertEquals(1, result.history.first().anilistId); assertEquals(1_000_000L, result.history.first().updatedAt)
        assertFalse(result.history.any { it.anilistId == 2 })
    }

    @Test fun caughtUpAiringRowsRemainAndLargeCountersStayCompact() {
        val airing = remote(1, 5).let { it.copy(media = it.media!!.copy(status = "RELEASING", nextAiringEpisode = NextAiringEpisode(episode = 6))) }
        val result = reconcileRemoteHistory(emptyList(), emptyList(), listOf(airing, remote(2, 1_000_000, total = null)), false)
        val caughtUp = result.history.first { it.anilistId == 1 }
        assertEquals(5.0, caughtUp.episodeNumber, 0.0); assertTrue(caughtUp.isEpisodeWatched(5.0))
        val large = result.history.first { it.anilistId == 2 }
        assertEquals(1_000_001.0, large.episodeNumber, 0.0); assertTrue(large.watchedEpisodes.isEmpty())
        assertEquals(1_000_001.0, large.inferredWatchedBefore!!, 0.0); assertTrue(large.isEpisodeWatched(1_000_000.0))
    }
}
