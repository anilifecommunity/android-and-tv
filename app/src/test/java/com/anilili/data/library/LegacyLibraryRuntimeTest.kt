package com.anilili.data.library

import android.app.Application
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.storage.*
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LegacyLibraryRuntimeTest {
    private lateinit var database: MediaDatabase
    private val name = "library-runtime.db"
    private var profile = "profile"
    private val history = HistoryEntry(42, "Title", null, 3.0, provider = "chosen", category = "sub", updatedAt = 10,
        positionMs = 30, durationMs = 1000, watchedEpisodes = setOf(1.0), inferredWatchedBefore = 3.0, unwatchedEpisodes = setOf(2.0),
        resumePoints = mapOf("3.00" to EpisodeResume(30, 1000), "2.50" to EpisodeResume(25, 100)))
    private val source get() = LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(listOf(history))))
    private val published = CopyOnWriteArrayList<LegacyLibraryState>()
    private val reads = AtomicInteger()
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private fun runtime(publish: (LegacyLibraryState) -> Unit = { published += it },
        read: MediaDatabase.Transaction.() -> LegacyLibraryState = { reads.incrementAndGet(); legacyLibraryState() }) =
        LegacyLibraryRuntime(database, { profile }, publish, read)
    private suspend fun stored() = database.transaction("profile") { legacyLibraryState() }
    private suspend fun all() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it, limit = 1000) } to outbox(true) }

    @Test fun preparedStartupAdmitsNoWriterOrViewUntilSettingsFinishAndIncludesInterveningNativeChanges() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source, deferReadiness = true)
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Loading); assertTrue(published.isEmpty())
        val writer = async(start = CoroutineStart.UNDISPATCHED) { owner.mutate { account -> removeLegacyHistory(account, setOf(42)) } }
        assertFalse(writer.isCompleted)
        database.transaction("profile") { changeLegacySaves(accountScope(), listOf(WatchlistEntry(7, "External native row", null)), emptySet(), false) }
        var signaled = false
        owner.finishInitialization {
            assertEquals(listOf(7), published.last().watchlist.map { it.anilistId })
            signaled = true
        }
        writer.await()
        assertTrue(signaled); assertTrue(stored().history.isEmpty())
        assertEquals(stored(), published.last())
    }

    @Test fun preparedStartupCannotPublishAnotherProfileAndRetryDoesNotRecaptureOldPreferences() = runBlocking<Unit> {
        val owner = runtime(); var captures = 0
        owner.initialize(deferReadiness = true) { captures++; source }
        profile = "other"
        try { owner.finishInitialization(); fail("Wrong profile published prepared data") } catch (_: StaleAccountScopeException) { }
        assertTrue(published.isEmpty()); assertTrue(owner.readiness.value is LegacyLibraryReadiness.Failed)
        profile = "profile"
        owner.initialize(deferReadiness = true) { captures++; error("Recovery input was read twice") }
        owner.finishInitialization()
        assertEquals(1, captures); assertEquals(stored(), published.single())
    }

    private fun tracker(key: Char, generation: Long = 1L) = com.anilili.data.auth.TrackerSession(
        com.anilili.data.auth.AccountService.ANILIST, key.toString().repeat(64), generation)

    @Test fun physicalClocksSurviveTrackerReplacementWhileOldRemoteResponsesRemainRejected() = runBlocking<Unit> {
        var active = tracker('a')
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); val playing = owner.capture()
        owner.changeTracker { active = tracker('b') }
        assertTrue(owner.withPhysicalTicket(playing) { current -> owner.checkpoint(42, 3.0, 777, 1000, false, current) })
        assertEquals(777L, stored().history.single().resumeFor(3.0)!!.positionMs)
        val before = all()
        try { owner.mutate(playing) { account -> removeLegacyHistory(account, setOf(42)) }; fail("Old remote response was rebound") }
        catch (_: StaleAccountScopeException) {}
        assertEquals(before, all())
    }

    @Test fun physicalRebasingNeverCrossesAProfileOrCloudBinding() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source); val playing = owner.capture()
        profile = "other"
        try { owner.withPhysicalTicket(playing) { fail("Other profile admitted") }; fail("Profile guard lost") }
        catch (_: StaleAccountScopeException) {}
        profile = "profile"
        database.transaction(profile) { activateBinding(CloudBinding("account", "remote")) }
        val before = all()
        try { owner.withPhysicalTicket(playing) { owner.checkpoint(42, 3.0, 999, 1000, false, it) }; fail("Cloud binding guard lost") }
        catch (_: StaleAccountScopeException) {}
        assertEquals(before, all())
    }

    @Test fun repeatedTrackerChurnRetainsAnAcceptedClockForRetryInsteadOfPretendingItWasSaved() = runBlocking<Unit> {
        var active = tracker('a'); var churn = true
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); val playing = owner.capture()
        val writer = LibraryPlaybackWriter(this, playing, { false }, {})
        val save = writer.submit { origin -> owner.withPhysicalTicket(requireNotNull(origin)) { current ->
            if (churn) active = tracker(if (active.key.first() == 'a') 'b' else 'a', 2)
            owner.checkpoint(42, 3.0, 777, 1000, false, current)
        } }
        try { save.await(); fail("Churn claimed a saved clock") } catch (_: IOException) {}
        assertTrue(writer.saveFailed.value)
        assertEquals(30L, stored().history.single().positionMs)
        churn = false; writer.quiesce(); writer.close()
        assertEquals(777L, stored().history.single().positionMs)
    }

    private suspend fun seedAccountSnapshot(owner: LegacyLibraryRuntime) {
        owner.mutate { account ->
            upsertLegacyHistory(account, history.copy(anilistId = 43, fromRemote = true), automatic = false, privateSession = false)
            replaceLegacyRemoteCache(account, listOf(RemoteListStatus(42, "CURRENT")), listOf(RemoteListScore(42, 8.0)))
            changeLegacySaves(account, listOf(WatchlistEntry(7, "Keep local save", null)), emptySet(), false)
        }
    }

    @Test fun privateQueueReadsCatchUpOnceWithoutRescanningTheLibraryForEveryDelivery() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source)
        val target = LegacyTrackerTarget(com.anilili.data.auth.AccountService.ANILIST, "a".repeat(64))
        database.transaction("profile") { queueLegacyProgress(accountScope(), 42, "legacy-episode:3", 3, 12, listOf(target)) }
        val first = owner.inspect { pendingLegacyProgress(target).single() }
        val readCount = reads.get(); val publicationCount = published.size
        assertEquals(first, owner.inspect { legacyProgressDelivery(first.event.id, target) })
        assertEquals(readCount, reads.get()); assertEquals(publicationCount, published.size)
        val ticket = owner.capture(); profile = "other"
        var queried = false
        try { owner.inspect(ticket) { queried = true }; fail("Stale profile queue was inspected") } catch (_: StaleAccountScopeException) { }
        assertFalse(queried)
    }

    @Test fun privateDeliveryWritesReadingTicksAndOtherProfilesDoNotRebuildTheAnimeFacade() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source)
        val observer = launch { owner.observeChanges() }
        val target = LegacyTrackerTarget(com.anilili.data.auth.AccountService.ANILIST, "a".repeat(64))
        val initialReads = reads.get(); val initialPublications = published.size
        val global = database.changes.value
        val revision = database.legacyChanges.value[profile] ?: 0L
        try {
            val event = owner.mutate { account -> queueLegacyProgress(account, 42, "legacy-episode:3", 3, 12, listOf(target)) }!!
            repeat(20) {
                owner.mutate { account -> retryLegacyProgress(account, requireNotNull(legacyProgressDelivery(event, target))) }
            }
            owner.mutate { account -> acknowledgeLegacyProgress(account, requireNotNull(legacyProgressDelivery(event, target))) }
            val sourceRef = com.anilili.data.model.MediaSourceRef("native", "repo", "provider", "unrelated", com.anilili.data.model.IdentityProvenance("runtime-test"))
            val comic = com.anilili.data.model.MediaRef(com.anilili.data.model.MediaKind.COMIC, sourceRef.mediaKey(com.anilili.data.model.MediaKind.COMIC), emptyList(), sourceRef = sourceRef)
            val account = database.accountScope(profile)
            repeat(10) { com.anilili.data.reading.ReadingProgressStore(database).save(profile, comic, "chapter", it + 1, 20, false, account = account) }
            database.transaction("other") {
                put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                    put("ref", storageJson.encodeToJsonElement(com.anilili.data.model.legacyAndroidAnimeRef(77)))
                    put("title", "Other viewer")
                }))
            }
            yield()
            assertEquals(revision, database.legacyChanges.value[profile] ?: 0L)
            assertTrue(database.changes.value > global)
            assertEquals(initialReads, reads.get()); assertEquals(initialPublications, published.size)
            database.transaction(profile) { changeLegacySaves(account, listOf(WatchlistEntry(7, "Visible change", null)), emptySet(), false) }
            withTimeout(5000) { while (published.last().watchlist.none { it.anilistId == 7 }) yield() }
            assertEquals(initialReads + 1, reads.get()); assertEquals(stored(), published.last())
        } finally { observer.cancelAndJoin() }
    }

    @Test fun anObserverQueuedBehindOwnClockPublicationDoesNotUndoTheConstantTimeTickPath() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source)
        val observer = launch { owner.observeChanges() }
        try {
            repeat(20) { assertTrue(owner.checkpoint(42, 3.0, 100L + it, 1000, false)); yield() }
            assertEquals(1, reads.get())
            assertEquals(stored(), published.last())
        } finally { observer.cancelAndJoin() }
    }

    @Test fun accountTransitionBlocksNewReadersUntilCleanupAndKeepsPhysicalResumeAndLocalSaves() = runBlocking<Unit> {
        var active = tracker('a')
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); seedAccountSnapshot(owner)
        val old = owner.capture(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val transition = async(start = CoroutineStart.UNDISPATCHED) {
            owner.changeTracker { active = tracker('b'); entered.complete(Unit); release.await() }
        }
        entered.await()
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Loading)
        val read = async(start = CoroutineStart.UNDISPATCHED) { owner.snapshot() }
        assertFalse(read.isCompleted)
        release.complete(Unit); transition.await()
        val state = read.await()
        assertEquals(listOf(42), state.history.map { it.anilistId })
        assertEquals(listOf(7), state.watchlist.map { it.anilistId })
        assertTrue(state.remoteStatuses.isEmpty()); assertTrue(state.remoteScores.isEmpty())
        assertEquals(state, published.last())
        try { owner.mutate(old) { account -> removeLegacyHistory(account, setOf(42)) }; fail("Old account callback was admitted") }
        catch (_: StaleAccountScopeException) { }
        database.transaction("profile") { assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-43:unit:legacy-episode:3")) }
    }

    @Test fun coldStartAfterCredentialPublicationCleansThePreviousOwnersSnapshotBeforePublishing() = runBlocking<Unit> {
        var active = tracker('a')
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); seedAccountSnapshot(owner)
        val before = stored()
        active = tracker('b') // Model a process stop after credential commit, before local cleanup.
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        val restored = mutableListOf<LegacyLibraryState>()
        val reopened = LegacyLibraryRuntime(database, { profile }, { restored += it }, activeTracker = { active })
        reopened.initialize { error("A migrated profile must not reload or normalize old preferences") }
        assertEquals(1, restored.size)
        assertTrue(restored.single().remoteStatuses.isEmpty()); assertTrue(restored.single().remoteScores.isEmpty())
        assertEquals(listOf(42), restored.single().history.map { it.anilistId })
        assertEquals(before.watchlist, restored.single().watchlist)
        assertEquals(stored(), restored.single())
    }

    @Test fun cancelledTransitionStillCommitsTheActualIdentityBeforeOpeningAdmissionAgain() = runBlocking<Unit> {
        var active = tracker('a')
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); seedAccountSnapshot(owner)
        val entered = CompletableDeferred<Unit>()
        val transition = launch {
            owner.changeTracker { active = tracker('b'); entered.complete(Unit); awaitCancellation() }
        }
        entered.await(); transition.cancelAndJoin()
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Ready)
        assertTrue(owner.snapshot().remoteStatuses.isEmpty())
        assertEquals(stored(), published.last())
    }

    @Test fun failedCleanupCannotPublishOldOwnershipAsReadyAndRetryUsesTheCommittedCredential() = runBlocking<Unit> {
        var active = tracker('a'); var broken = false
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, {
            if (broken) throw IOException("Cleanup readback failed")
            legacyLibraryState()
        }, activeTracker = { active })
        owner.initialize(source); seedAccountSnapshot(owner)
        val before = all(); val count = published.size
        broken = true
        try { owner.changeTracker { active = tracker('b') }; fail("Failed cleanup reported success") } catch (_: IOException) { }
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Failed)
        assertEquals(before, all()); assertEquals(count, published.size)
        broken = false
        owner.initialize { error("Retry must not replay the recovery snapshot") }
        assertTrue(owner.snapshot().remoteStatuses.isEmpty())
        assertEquals(listOf(42), stored().history.map { it.anilistId })
    }

    @Test fun failedCredentialExchangeRetainsThePreviousAccountsSnapshot() = runBlocking<Unit> {
        val active = tracker('a')
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, activeTracker = { active })
        owner.initialize(source); seedAccountSnapshot(owner)
        val before = all(); val count = published.size
        try { owner.changeTracker { throw IOException("Exchange refused") }; fail("Failed exchange reported success") } catch (_: IOException) { }
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Ready)
        assertEquals(before, all()); assertEquals(count, published.size)
        assertEquals("CURRENT", owner.snapshot().remoteStatuses.single().status)
    }

    @Test fun trackerChangesRejectOldCallbacksButAdmitNewSessionsWithoutReimportingTheProfile() = runBlocking<Unit> {
        var tracker: com.anilili.data.auth.TrackerSession? = null
        var rotateDuringRead = false
        val replacement = com.anilili.data.auth.TrackerSession(com.anilili.data.auth.AccountService.MAL, "b".repeat(64), 2)
        val owner = LegacyLibraryRuntime(database, { profile }, { published += it }, {
            legacyLibraryState().also { if (rotateDuringRead) tracker = replacement }
        }, activeTracker = { tracker })
        owner.initialize(source); val guest = owner.capture()
        tracker = com.anilili.data.auth.TrackerSession(com.anilili.data.auth.AccountService.ANILIST, "a".repeat(64), 1)
        try { owner.mutate(guest) { account -> removeLegacyHistory(account, setOf(42)) }; fail("Old guest callback ran") }
        catch (_: StaleAccountScopeException) { }
        val observer = launch { owner.observeChanges() }
        try {
            owner.mutate { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Saved", null)), emptySet(), false) }
            yield(); assertTrue(owner.readiness.value is LegacyLibraryReadiness.Ready)
            val before = stored(); rotateDuringRead = true
            try { owner.mutate { account -> removeLegacyHistory(account, setOf(42)) }; fail("Changed tracker session committed") }
            catch (_: StaleAccountScopeException) { }
            rotateDuringRead = false
            assertEquals(before, stored()); assertEquals(before, published.last())
            owner.mutate { account -> removeLegacyHistory(account, setOf(42)) }
            assertTrue(stored().history.isEmpty()); assertEquals(stored(), published.last())
        } finally { observer.cancelAndJoin() }
    }

    @Test fun snapshotMetadataAdvancesAfterCommittedPublicationAndNeverForARolledBackSnapshot() = runBlocking<Unit> {
        var broken = false
        val owner = runtime(read = { if (broken) throw IOException("Readback failed"); legacyLibraryState() })
        owner.initialize(source)
        var callbacks = 0
        owner.mutate(onCommitted = { changed: Set<Int> ->
            assertEquals(setOf(7), changed)
            assertEquals(published.last(), runBlocking { stored() })
            assertEquals(listOf(7), published.last().watchlist.map { it.anilistId })
            callbacks++
        }) { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Saved", null)), emptySet(), false) }
        val before = stored(); broken = true
        try {
            owner.mutate(onCommitted = { _: Set<Int> -> callbacks++ }) { account -> removeLegacyHistory(account, setOf(42)) }
            fail("Readback failure reported committed metadata")
        } catch (_: IOException) { }
        assertEquals(1, callbacks); assertEquals(before, stored()); assertEquals(before, published.last())
    }

    @Test fun firstWriterWaitsForInitializationAndEveryPublishedViewAlreadyExistsOnDisk() = runBlocking<Unit> {
        val owner = runtime(publish = { view ->
            assertEquals(view, runBlocking { stored() })
            published += view
        })
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            owner.mutate { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Saved", null)), emptySet(), false) }
        }
        assertFalse(pending.isCompleted); assertTrue(published.isEmpty())
        owner.initialize(source)
        assertEquals(setOf(7), pending.await()); assertEquals(listOf(7), published.last().watchlist.map { it.anilistId })
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Ready)
    }

    @Test fun clockTicksPublishExactlyTheTypedViewWithoutWholeLibraryReads() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source)
        assertEquals(1, reads.get())
        for (number in listOf(3.0, 2.5, 0.0000001, 2_147_483_648.0) + (10..39).map(Int::toDouble)) {
            assertTrue(owner.checkpoint(42, number, 777, 1000, false))
            assertEquals(stored(), published.last())
        }
        assertEquals(1, reads.get())
        val count = published.size; val revision = database.changes.value
        assertFalse(owner.checkpoint(42, 39.0, 777, 1000, false))
        assertEquals(count, published.size); assertEquals(revision, database.changes.value)
        assertFalse(owner.checkpoint(42, 1.0, 800, 1000, false))
        assertFalse(owner.checkpoint(42, 3.0, 800, 1000, true))
        assertEquals(count, published.size); assertEquals(1, reads.get())
    }

    @Test fun outsideWriteIsLoadedOnceBeforeTheNextClockAndNoStateIsLost() = runBlocking<Unit> {
        val owner = runtime(); owner.initialize(source)
        val account = database.accountScope("profile")
        database.transaction("profile") { changeLegacySaves(account, listOf(WatchlistEntry(7, "Outside", null)), emptySet(), false) }
        assertTrue(owner.checkpoint(42, 3.0, 444, 1000, false))
        assertEquals(2, reads.get()); assertEquals(stored(), published.last())
        assertEquals(7, published.last().watchlist.single().anilistId)
        assertTrue(owner.checkpoint(42, 3.0, 555, 1000, false)); assertEquals(2, reads.get())
    }

    @Test fun outsideCommitDuringPublicationCannotBeMistakenForTheOwnersOwnRevision() = runBlocking<Unit> {
        val events = Channel<LegacyLibraryState>(Channel.UNLIMITED)
        var inject = false
        val account = database.accountScope("profile")
        val owner = runtime(publish = { view ->
            if (inject) {
                inject = false
                runBlocking { database.transaction("profile") {
                    changeLegacySaves(account, listOf(WatchlistEntry(7, "Racing", null)), emptySet(), false)
                } }
            }
            published += view; events.trySend(view)
        })
        owner.initialize(source)
        val observer = launch(Dispatchers.Default) { owner.observeChanges() }
        try {
            inject = true
            assertTrue(owner.checkpoint(42, 3.0, 888, 1000, false))
            val caughtUp = withTimeout(5000) {
                var view = events.receive()
                while (view.watchlist.none { it.anilistId == 7 }) view = events.receive()
                view
            }
            assertEquals(stored(), caughtUp); assertEquals(2, reads.get())
        } finally { observer.cancelAndJoin(); events.close() }
    }

    @Test fun failedMutationOrReadbackPublishesNothingAndKeepsClaimedOperationsAcrossReopen() = runBlocking<Unit> {
        var failRead = false
        database.importLegacyProfile("profile", source)
        val rows = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it, limit = 1000) } }
        database.transaction("profile") {
            activateBinding(CloudBinding("account", "remote")); rows.forEach { put(it) }; claimOutbox()
        }
        val owner = runtime(read = { if (failRead) throw IOException("fixture readback"); reads.incrementAndGet(); legacyLibraryState() })
        owner.initialize(source)
        val ticket = owner.capture(); val before = all(); val count = published.size; val revision = database.changes.value
        assertTrue(before.second.isNotEmpty()); assertTrue(before.second.all { it.sent })
        failRead = true
        try { owner.mutate(ticket) { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Fail", null)), emptySet(), true) }
            fail("Failed readback committed") } catch (_: IOException) { }
        failRead = false
        assertEquals(before, all()); assertEquals(count, published.size); assertEquals(revision, database.changes.value)
        try { owner.mutate(ticket) { account ->
            changeLegacySaves(account, listOf(WatchlistEntry(8, "Fail", null)), emptySet(), true)
            throw IOException("fixture mutation")
        }; fail("Interrupted write committed") } catch (_: IOException) { }
        assertEquals(before, all()); assertEquals(count, published.size)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, all())
    }

    @Test fun failedInitializationCanRetryButOldTicketsAndWrongProfilesCannotWrite() = runBlocking<Unit> {
        val owner = runtime(); val stale = owner.capture()
        try { owner.initialize(LegacyMediaSnapshot(mapOf("history" to "not-json"))); fail("Invalid source initialized") }
        catch (_: IllegalArgumentException) { }
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Failed); assertTrue(published.isEmpty())
        owner.initialize(source)
        val before = all(); val count = published.size
        try { owner.mutate(stale) { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Stale", null)), emptySet(), false) }
            fail("Old generation wrote") } catch (_: StaleAccountScopeException) { }
        val ticket = owner.capture(); profile = "other"
        try { owner.checkpoint(42, 3.0, 777, 1000, false, ticket); fail("Old profile wrote") } catch (_: StaleAccountScopeException) { }
        profile = "profile"
        assertEquals(before, all()); assertEquals(count, published.size)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = all()
        try { owner.mutate(ticket) { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "Wrong account", null)), emptySet(), false) }
            fail("Old binding wrote") } catch (_: StaleAccountScopeException) { }
        assertEquals(bound, all()); assertEquals(count, published.size)
    }

    @Test fun sourceCaptureFailureIsActionableAndAnInitializedProfileNeverReadsOldPreferencesAgain() = runBlocking<Unit> {
        val owner = runtime()
        try { owner.initialize { throw IOException("fixture capture failure") }; fail("Capture failure was ignored") }
        catch (_: IOException) { }
        assertTrue(owner.readiness.value is LegacyLibraryReadiness.Failed); assertTrue(published.isEmpty())
        owner.initialize(source)
        val expected = stored()
        val reopened = runtime()
        var captures = 0
        reopened.initialize { captures++; throw IOException("old recovery input is unavailable") }
        assertEquals(0, captures); assertEquals(expected, published.last())
        assertTrue(reopened.readiness.value is LegacyLibraryReadiness.Ready)
    }
}
