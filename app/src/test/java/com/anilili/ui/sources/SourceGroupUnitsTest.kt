package com.anilili.ui.sources

import com.anilili.data.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SourceGroupUnitsTest {
    private fun ref(id: String, kind: MediaKind = MediaKind.ANIME): MediaRef {
        val source = MediaSourceRef("quickjs", "repository", "source", id, IdentityProvenance("fixture"))
        return MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
    }
    private fun row(id: String = "exact-unit") = GroupUnitRow(id, "Episode", "Season 2 · 3", true)

    @Test fun requestsAreLazySingleFlightBoundedAndCachedWithExactTypedIdentity() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        var calls = 0; var active = 0; var maximum = 0
        val cache = SourceGroupUnitCache {
            calls++; active++; maximum = maxOf(maximum, active)
            try { release.await(); listOf(row(it.kind.name)) } finally { active-- }
        }
        assertEquals(0, calls)
        val anime = ref("same"); val movie = ref("same", MediaKind.MOVIE); val third = ref("third")
        val jobs = listOf(anime, anime, movie, third).map { launch(start = CoroutineStart.UNDISPATCHED) { cache.load(it) } }
        assertEquals(2, calls)
        release.complete(Unit); jobs.joinAll()
        assertEquals(3, calls); assertEquals(2, maximum)
        assertEquals("ANIME", cache.entries[anime.target]!!.rows!!.single().id)
        assertEquals("MOVIE", cache.entries[movie.target]!!.rows!!.single().id)
        cache.load(anime)
        assertEquals(3, calls)
    }

    @Test fun oneSourceFailureKeepsOtherMembersAndNeedsExplicitRetryWithoutStoringTheException() = runBlocking<Unit> {
        var fail = true; var calls = 0
        val broken = ref("broken"); val safe = ref("safe")
        val cache = SourceGroupUnitCache { calls++; if (it == broken && fail) error("private source credentials"); listOf(row()) }
        cache.load(broken); cache.load(safe); cache.load(broken)
        assertEquals(2, calls)
        assertNull(cache.entries[broken.target]!!.rows)
        assertFalse(cache.entries[broken.target]!!.busy)
        assertEquals("exact-unit", cache.entries[safe.target]!!.rows!!.single().id)
        fail = false; cache.load(broken, retry = true)
        assertEquals(3, calls); assertNotNull(cache.entries[broken.target]!!.rows)
    }

    @Test fun cancellationRemovesPendingOwnershipAndAllowsANewLoad() = runBlocking<Unit> {
        var wait = true
        val cache = SourceGroupUnitCache { if (wait) awaitCancellation(); listOf(row()) }
        val member = ref("member")
        val job = launch(start = CoroutineStart.UNDISPATCHED) { cache.load(member) }
        assertTrue(cache.entries[member.target]!!.busy)
        job.cancelAndJoin()
        assertFalse(cache.entries.containsKey(member.target))
        wait = false; cache.load(member)
        assertEquals("exact-unit", cache.entries[member.target]!!.rows!!.single().id)
    }

    @Test fun cacheKeepsFourMembersAndEvictedMembersReloadWithoutChangingTheirUnitIds() = runBlocking<Unit> {
        var calls = 0
        val cache = SourceGroupUnitCache { calls++; listOf(row(it.mediaKey)) }
        val members = (0..4).map { ref(it.toString()) }
        members.forEach { cache.load(it) }
        assertEquals(4, cache.entries.size)
        assertFalse(cache.entries.containsKey(members.first().target))
        cache.load(members.first())
        assertEquals(6, calls); assertEquals(members.first().mediaKey, cache.entries[members.first().target]!!.rows!!.single().id)
    }

    @Test fun byteBudgetRetainsOneMaximumSizedListAndBoundsFailuresAsWellAsSuccesses() = runBlocking<Unit> {
        val large = List(20_000) { GroupUnitRow("i".repeat(128), "t".repeat(160), "l".repeat(320), true) }
        val cache = SourceGroupUnitCache { large }
        val first = ref("first"); val next = ref("next")
        cache.load(first); cache.load(next)
        assertEquals(setOf(next.target), cache.entries.keys)
        assertEquals(20_000, cache.entries[next.target]!!.rows!!.size)
        val failures = SourceGroupUnitCache { error("hidden") }
        repeat(10) { failures.load(ref(it.toString())) }
        assertEquals(4, failures.entries.size)
    }

    @Test fun invalidSummariesCannotEnterTheCacheAndEmptyResultsAreSuccessful() = runBlocking<Unit> {
        val member = ref("member")
        val invalid = SourceGroupUnitCache { listOf(GroupUnitRow("", "Episode", "", true)) }
        invalid.load(member)
        assertNull(invalid.entries[member.target]!!.rows)
        val empty = SourceGroupUnitCache { emptyList() }
        empty.load(member)
        assertEquals(emptyList<GroupUnitRow>(), empty.entries[member.target]!!.rows)
    }
}
