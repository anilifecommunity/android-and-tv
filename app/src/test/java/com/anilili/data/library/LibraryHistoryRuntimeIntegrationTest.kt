package com.anilili.data.library

import android.app.Application
import android.content.Context
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.backup.prepare
import com.anilili.data.model.*
import com.anilili.data.recs.TasteStore
import com.anilili.data.storage.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LibraryHistoryRuntimeIntegrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
    private val client = OkHttpClient()
    private val name = "library-history-runtime.db"
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private var profile = "profile"
    private var failReadback = false
    private var publications = 0
    private val row = HistoryEntry(42, "Current title", null, 3.0, provider = "chosen", category = "sub",
        positionMs = 30, durationMs = 100, updatedAt = 20, watchedEpisodes = setOf(1.0),
        resumePoints = mapOf("2.50" to EpisodeResume(40, 100)))
    private val source get() = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(row)),
        "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved title", null, addedAt = 10))),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", emptyList(), 5))),
    ))
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        AuthManager.init(context); MalAuthManager.init(context, client)
        com.anilili.data.privacy.IncognitoMode.init(context)
        runBlocking { assertTrue(com.anilili.data.privacy.IncognitoMode.set(false)) }
        assertTrue(prefs.edit().clear().putString("history", "untouched recovery input").commit())
        runtime = LegacyLibraryRuntime(database, { profile }, { state -> publications++; LibraryStore.acceptCommitted(state) }, {
            if (failReadback) throw IOException("Storage readback failed")
            legacyLibraryState()
        })
        LibraryStore.init(context, runtime)
    }
    @After fun close() {
        runBlocking { com.anilili.data.privacy.IncognitoMode.set(false) }
        LibraryStore.init(context)
        database.close(); context.deleteDatabase(name)
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
    }
    private suspend fun stored() = database.transaction("profile") { legacyLibraryState() }

    @Test fun restoreWaitsForAnAdmittedProviderRequestAndQueuedOldRequestsCannotRunAfterItsFence() = runBlocking<Unit> {
        runtime.initialize(source)
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        val previous = secure.load()
        try {
            runtime.changeTracker { secure.save("fixture-restore-provider-session"); AuthManager.init(context) }
            val old = runtime.capture()
            assertNotNull(old.tracker)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var staleEffect = false
            val older = async(start = CoroutineStart.UNDISPATCHED) {
                LibraryStore.accountRequest(old) { entered.complete(Unit); release.await() }
            }
            withTimeout(5000) { entered.await() }
            val restoring = async(start = CoroutineStart.UNDISPATCHED) {
                LibraryStore.withRestoreDeliveryFence(old) { it }
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { LibraryStore.accountRequest(old) { staleEffect = true } }
            }
            assertFalse(restoring.isCompleted)
            release.complete(Unit)
            withTimeout(5000) { older.await(); restoring.await() }
            val rejected = withTimeout(5000) { queued.await() }
            assertTrue(rejected.exceptionOrNull() is StaleAccountScopeException); assertFalse(staleEffect)
            LibraryStore.accountRequest(runtime.capture()) { assertFalse(staleEffect) }
        } finally {
            if (previous == null) secure.clear() else secure.save(previous)
            AuthManager.init(context)
        }
    }

    @Test fun restorePublishesFreshClockAuthorityAndOldPhysicalTicketsCannotOverwriteAdoptedTitlesAcrossReconnect() = runBlocking<Unit> {
        runtime.initialize(source)
        val old = runtime.capture()
        val backup = LibraryStore.exportBackup(old)
        val plan = LibraryStore.previewBackup(backup.prepare(), com.anilili.data.backup.BackupTitlePolicy.USE_BACKUP, old)
        LibraryStore.restoreBackup(plan, old)
        val fresh = runtime.capture()
        assertTrue(requireNotNull(fresh.physical).generation > requireNotNull(old.physical).generation)
        runtime.changeTracker { }
        try { LibraryStore.updateProgress(42, 3.0, 80, 100, old); fail("Old clock borrowed restore/reconnect authority") }
        catch (_: StalePhysicalProgressException) {}
        assertEquals(30L, stored().history.single().positionMs)
        val current = runtime.capture()
        LibraryStore.updateProgress(42, 3.0, 45, 100, current)
        assertEquals(45L, stored().history.single().positionMs)
        val reopened = LegacyLibraryRuntime(database, { profile }, {})
        reopened.initialize(LegacyMediaSnapshot(emptyMap()))
        assertEquals(current.physical!!.generation, reopened.capture().physical!!.generation)
    }

    @Test fun aReviewedHistoricalCountCannotRemoveTheCurrentPhysicalContinueRow() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        secure.save("fixture-reviewed-count-owner"); AuthManager.init(context)
        try {
        val tracker = requireNotNull(AuthManager.session())
        val owner = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted, activeTracker = { tracker })
        LibraryStore.init(context, owner); owner.initialize(source)
        val ticket = owner.capture(); val target = LegacyTrackerTarget(tracker.service, tracker.key)
        val delivery = database.transaction(profile) {
            queueLegacyProgress(accountScope(), 42, "legacy-episode:5", 5, 5, listOf(target), LegacyProgressOrigin.REVIEW)
            pendingLegacyProgress(target).single()
        }
        val before = LibraryStore.history.value
        LibraryStore.confirmRemoteProgress(42, "COMPLETED", 5, ticket, delivery)
        assertEquals(before, LibraryStore.history.value)
        database.transaction(profile) { assertTrue(pendingLegacyProgress(target).isEmpty()); assertEquals(before, legacyLibraryState().history) }
        } finally { secure.clear(); AuthManager.init(context) }
    }

    @Test fun anOldLocalAcknowledgmentCannotRemoveANewerClockOnTheSameEpisode() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        secure.save("fixture-original-clock-owner"); AuthManager.init(context)
        try {
        val tracker = requireNotNull(AuthManager.session())
        val owner = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted, activeTracker = { tracker })
        LibraryStore.init(context, owner); owner.initialize(source)
        val ticket = owner.capture(); val target = LegacyTrackerTarget(tracker.service, tracker.key)
        val delivery = database.transaction(profile) {
            val id = requireNotNull(queueLegacyProgress(accountScope(), 42, "legacy-episode:3", 3, 3, listOf(target)))
            val event = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "progress-event:$id"))
            put(LocalEntity(event.collection, JsonObject(event.value + ("createdAt" to JsonPrimitive(0L)))))
            pendingLegacyProgress(target).single()
        }
        val before = LibraryStore.history.value
        LibraryStore.confirmRemoteProgress(42, "COMPLETED", 3, ticket, delivery)
        assertEquals(before, LibraryStore.history.value)
        database.transaction(profile) { assertTrue(pendingLegacyProgress(target).isEmpty()) }
        } finally { secure.clear(); AuthManager.init(context) }
    }

    @Test fun actualFacadeCommitsSimklAloneAndItsAckSurvivesAPrimaryTrackerFenceWithoutChangingTheClock() = runBlocking<Unit> {
        profile = com.anilili.data.profiles.Profiles.storageProfileId
        val sync = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<Boolean>>(
            com.anilili.data.settings.SettingsStore::class.java, "_autoSyncAniList")
        val originalSync = sync.value
        sync.value = true // This fixture explicitly opts in; startup fixtures deliberately leave it off.
        val secure = com.anilili.data.auth.SecureTokenStore(context, com.anilili.data.auth.SecureTokenStore.KEY_SIMKL_TOKENS)
        secure.save(storageJson.encodeToString(com.anilili.data.auth.SimklTokens("fixture-access", "fixture-refresh",
            System.currentTimeMillis() + 3_600_000, sessionId = "fixture-native-simkl")))
        com.anilili.data.auth.SimklAuthManager.init(context, client)
        try {
            runtime.initialize(source)
            val origin = requireNotNull(LibraryStore.captureWriteTicket())
            val login = requireNotNull(com.anilili.data.auth.SimklAuthManager.session())
            assertEquals(origin.profile, login.profile)
            assertFalse(LibraryStore.historyFor(42)!!.isEpisodeWatched(3.0))
            LibraryStore.setEpisodeWatched(42, 3.0, true, totalEpisodes = 12, ticket = origin)
            assertTrue(LibraryStore.historyFor(42)!!.isEpisodeWatched(3.0))
            val target = LegacyTrackerTarget(LegacyProgressService.SIMKL, login.key)
            val delivery = database.transaction(profile) { pendingLegacyProgress(target).single() }
            val before = LibraryStore.history.value
            runtime.changeTracker {} // Different primary-list epoch, same physical owner.
            assertEquals(delivery, LibraryStore.queuedSimklProgress(delivery.event.id, login.key, origin))
            assertTrue(LibraryStore.settleSimklProgress(delivery, origin))
            assertEquals(before, LibraryStore.history.value)
            database.transaction(profile) {
                assertTrue(animeLocalRoleRows("progress-event").isEmpty())
                assertTrue(animeLocalRoleRows("progress-delivery").isEmpty())
            }
            assertFalse(LibraryStore.settleSimklProgress(delivery, origin))
        } finally { sync.value = originalSync; secure.clear(); com.anilili.data.auth.SimklAuthManager.init(context, client) }
    }

    @Test fun theActualPlaybackFacadeKeepsThePhysicalClockWhenItsOriginalTrackerChanges() = runBlocking<Unit> {
        var tracker: com.anilili.data.auth.TrackerSession? = null
        val owner = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted, activeTracker = { tracker })
        LibraryStore.init(context, owner); owner.initialize(source)
        val playing = LibraryStore.captureWriteTicket()
        owner.changeTracker { tracker = com.anilili.data.auth.TrackerSession(AccountService.ANILIST, "a".repeat(64), 1) }
        LibraryStore.updateProgress(42, 3.0, 75, 100, playing)
        assertEquals(75L, LibraryStore.historyFor(42)!!.resumeFor(3.0)!!.positionMs)
        assertEquals(stored().history, LibraryStore.history.value)
        val before = stored()
        try { LibraryStore.confirmRemoteProgress(42, "COMPLETED", 4, playing); fail("Old provider ACK adopted current tracker") }
        catch (_: StaleAccountScopeException) {}
        assertEquals(before, stored())
    }

    @Test fun providerRequestsQueuedBeforeAGenerationFenceRecheckAfterTakingTheMutex() = runBlocking<Unit> {
        com.anilili.data.auth.SecureTokenStore(context).save("fixture-provider-request")
        AuthManager.init(context)
        runtime.initialize(source)
        val ticket = LibraryStore.captureWriteTicket()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val first = async { runCatching { LibraryStore.accountRequest(ticket) { entered.complete(Unit); release.await() } } }
        var queuedRan = false
        try {
            withTimeout(5000) { entered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { LibraryStore.accountRequest(ticket) { queuedRan = true } }
            }
            assertFalse(queued.isCompleted)
            runtime.changeTracker {} // Same credential, new authority epoch.
            release.complete(Unit)
            assertTrue(first.await().exceptionOrNull() is StaleAccountScopeException)
            assertTrue(queued.await().exceptionOrNull() is StaleAccountScopeException)
            assertFalse(queuedRan)
        } finally {
            release.complete(Unit)
            com.anilili.data.auth.SecureTokenStore(context).clear()
            AuthManager.init(context)
        }
    }

    @Test fun coldRemovalWaitsAndPublishesOnlyTheCommittedHistoryWithoutDeletingSavedClocksOrLists() = runBlocking<Unit> {
        val recovery = prefs.all.toMap()
        val remove = async(start = CoroutineStart.UNDISPATCHED) { LibraryStore.removeHistory(42, false) }
        assertFalse(remove.isCompleted); assertTrue(LibraryStore.history.value.isEmpty())
        runtime.initialize(source); remove.await()
        val state = stored()
        assertTrue(state.history.isEmpty()); assertEquals(state.history, LibraryStore.history.value)
        assertEquals(state.watchlist, LibraryStore.watchlist.value); assertEquals(listOf(42), state.watchlist.map { it.anilistId })
        assertEquals(state.customLists, CustomListStore.lists.value); assertEquals("Keep", state.customLists.single().name)
        database.transaction("profile") {
            assertEquals(40L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
        assertEquals(recovery, prefs.all)
    }

    @Test fun failedRemovalRollsBackAndDoesNotPublishSuccess() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val shown = LibraryStore.history.value
        failReadback = true
        try { LibraryStore.removeHistory(42); fail("Failed transaction reported success") }
        catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(shown, LibraryStore.history.value)
    }

    @Test fun delayedClearOrRestoreCannotWriteToTheNextProfile() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val ticket = LibraryStore.captureWriteTicket()
        profile = "other"
        try { LibraryStore.clearHistory(ticket); fail("Stale clear succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.restoreHistory(listOf(row.copy(anilistId = 43)), ticket); fail("Stale restore succeeded") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
    }

    @Test fun restoreUsesDatedMergeAndFailureRollsBackEveryCandidate() = runBlocking<Unit> {
        runtime.initialize(source)
        assertEquals(0, LibraryStore.restoreHistory(listOf(row.copy(updatedAt = 10, episodeNumber = 1.0))))
        val newer = row.copy(anilistId = 43, updatedAt = 30)
        assertEquals(1, LibraryStore.restoreHistory(listOf(newer)))
        assertEquals(listOf(43, 42), LibraryStore.history.value.map { it.anilistId })
        assertEquals(40L, LibraryStore.historyFor(43)!!.resumeFor(2.5)!!.positionMs)
        val before = stored()
        try { LibraryStore.restoreHistory(listOf(row.copy(anilistId = 44, updatedAt = 40), row.copy(anilistId = 45, positionMs = -1))); fail("Invalid restore succeeded") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
        database.close(); database = MediaDatabase(context, name)
        assertEquals(before, stored())
    }

    @Test fun confirmedCompletionCannotRemoveANewerRewatchAndClearKeepsPhysicalProgress() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.finishedOnAccount(42, 2)
        assertEquals(listOf(row), LibraryStore.history.value)
        LibraryStore.finishedOnAccount(42, 3)
        assertTrue(LibraryStore.history.value.isEmpty())
        LibraryStore.restoreHistory(listOf(row))
        LibraryStore.clearHistory()
        assertTrue(stored().history.isEmpty()); assertEquals(listOf(42), stored().watchlist.map { it.anilistId })
        database.transaction("profile") { assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")) }
    }

    private fun remote(id: Int, status: String = "CURRENT", progress: Int = 8, score: Double = 7.0,
        lists: List<String> = emptyList(), hidden: Boolean = false) = MediaListEntry(
        progress = progress, status = status, score = score, updatedAt = 30,
        media = Media(id, title = MediaTitle(english = "Remote $id"), episodes = 12),
        customLists = lists, hiddenFromStatusLists = hidden,
    )

    @Test fun accountRefreshCommitsHistoryCachesAndCustomOnlyMembershipTogether() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.hydrateRemoteLibrary(listOf(remote(42), remote(43, lists = listOf("Remote"), hidden = true)),
            listOf("Keep", "Remote"), AccountService.ANILIST)
        val state = stored()
        assertEquals(state.history, LibraryStore.history.value)
        assertEquals(9.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
        assertEquals("chosen", LibraryStore.historyFor(42)!!.provider)
        assertEquals(mapOf(42 to "CURRENT"), LibraryStore.remoteStatuses.value)
        assertEquals(mapOf(42 to 7.0), LibraryStore.remoteScores.value)
        assertEquals(listOf(43), CustomListStore.list("Remote")!!.entries.map { it.anilistId })
        assertNull(LibraryStore.historyFor(43)); assertFalse(LibraryStore.isInWatchlist(43))
        assertEquals(state.customLists, CustomListStore.lists.value)
        assertEquals(state.remoteStatuses.associate { it.anilistId to it.status }, LibraryStore.remoteStatuses.value)
        assertEquals(listOf(42), TasteStore.ratings.value.map { it.anilistId })
        assertFalse(prefs.contains("taste_ratings"))
        val ratings = TasteStore.ratings.value
        LibraryStore.updateProgress(42, LibraryStore.historyFor(42)!!.episodeNumber, 20, 100)
        assertSame("A playback tick rebuilt unrelated account recommendations", ratings, TasteStore.ratings.value)
        assertNull(LibraryStore.historyFor(42)!!.resumeFor(2.5))
        database.transaction("profile") {
            assertEquals(40L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
    }

    @Test fun nativeOfflineRecommendationsReopenFromCanonicalStatusAndScoreWithoutOldAccountPreferences() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.hydrateRemoteLibrary(listOf(remote(42)), service = null)
        database.close(); database = MediaDatabase(context, name)
        runtime = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted)
        LibraryStore.init(context, runtime)
        assertTrue(TasteStore.ratings.value.isEmpty())
        runtime.initialize(source)
        assertEquals(listOf(42), TasteStore.ratings.value.map { it.anilistId })
        assertEquals("CURRENT", TasteStore.ratings.value.single().status)
        assertEquals(7.0, TasteStore.ratings.value.single().score, 0.0)
        assertFalse(prefs.contains("taste_ratings"))
    }

    @Test fun invalidAccountSnapshotRollsBackThePrecedingHistoryAndCacheEdits() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored()
        val ratings = TasteStore.ratings.value
        try {
            LibraryStore.hydrateRemoteLibrary(listOf(remote(42, score = 11.0), remote(43, lists = listOf("New"))),
                listOf("New"), AccountService.ANILIST)
            fail("Invalid snapshot succeeded")
        } catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
        assertEquals(before.customLists, CustomListStore.lists.value)
        assertTrue(LibraryStore.remoteStatuses.value.isEmpty()); assertTrue(LibraryStore.remoteScores.value.isEmpty())
        assertEquals(ratings, TasteStore.ratings.value)
    }

    @Test fun nativeAccountRatingsFollowCommittedOwnerAndKeepOriginalCacheAndLocalFeedback() = runBlocking<Unit> {
        val original = "original unassigned account cache"
        assertTrue(prefs.edit().putString("taste_ratings", original).commit())
        LibraryStore.init(context, runtime)
        runtime.initialize(source)
        TasteStore.recordDice(77, opened = true)
        val feedback = TasteStore.feedback.value
        val persistedFeedback = prefs.getString("taste_dice", null)
        LibraryStore.hydrateRemoteLibrary(listOf(remote(42)), service = null)
        assertEquals(listOf(42), TasteStore.ratings.value.map { it.anilistId })
        assertEquals(original, prefs.getString("taste_ratings", null))

        val old = runtime.capture()
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        val previous = secure.load()
        try {
            runtime.changeTracker { secure.save("fixture-taste-owner"); AuthManager.init(context) }
            assertTrue(TasteStore.ratings.value.isEmpty())
            LibraryStore.hydrateRemoteLibrary(listOf(remote(43)), service = null)
            try {
                LibraryStore.hydrateRemoteLibrary(listOf(remote(42)), service = null, ticket = old)
                fail("An old account replaced current recommendations")
            } catch (_: StaleAccountScopeException) { }
            assertEquals(listOf(43), TasteStore.ratings.value.map { it.anilistId })
            LibraryStore.clearRemoteLibrary()
            assertTrue(TasteStore.ratings.value.isEmpty())
            assertEquals(original, prefs.getString("taste_ratings", null))
            assertEquals(feedback, TasteStore.feedback.value)
            assertEquals(persistedFeedback, prefs.getString("taste_dice", null))
        } finally {
            if (previous == null) secure.clear() else secure.save(previous)
            AuthManager.init(context)
        }
    }

    @Test fun incognitoRandomChoicesDoNotChangeExistingFeedbackOrItsStoredHistory() = runBlocking<Unit> {
        runtime.initialize(source)
        TasteStore.recordDice(77, opened = true)
        val before = TasteStore.feedback.value
        val persisted = prefs.getString("taste_dice", null)
        try {
            assertTrue(com.anilili.data.privacy.IncognitoMode.set(true))
            TasteStore.recordDice(77, opened = false)
            TasteStore.recordDice(78, opened = true)
            assertEquals(before, TasteStore.feedback.value)
            assertEquals(persisted, prefs.getString("taste_dice", null))
        } finally { assertTrue(com.anilili.data.privacy.IncognitoMode.set(false)) }
        TasteStore.recordDice(78, opened = true)
        assertTrue(TasteStore.feedback.value.containsKey(78))
    }

    @Test fun cacheEditsPreserveOtherRemoteRowsAndCannotCreateLocalTitlesOrCrossProfiles() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.updateRemoteStatus(44, " completed "); LibraryStore.updateRemoteScore(45, 8)
        assertEquals(mapOf(44 to "COMPLETED"), LibraryStore.remoteStatuses.value)
        assertEquals(mapOf(45 to 8.0), LibraryStore.remoteScores.value)
        database.transaction("profile") { assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-44")); assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-45")) }
        val before = stored(); val ticket = LibraryStore.captureWriteTicket()
        profile = "other"
        try { LibraryStore.updateRemoteScore(45, 0, ticket); fail("Stale score succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.updateRemoteStatus(44, null, ticket); fail("Stale status succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.hydrateRemoteLibrary(listOf(remote(42)), service = null, ticket = ticket); fail("Stale snapshot succeeded") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored())
        failReadback = true
        try { LibraryStore.updateRemoteStatus(44, null); fail("Failed cache write succeeded") } catch (_: IOException) { }
        failReadback = false; assertEquals(before, stored()); assertEquals(mapOf(44 to "COMPLETED"), LibraryStore.remoteStatuses.value)
        LibraryStore.updateRemoteScore(45, 0); LibraryStore.updateRemoteStatus(44, null)
        assertTrue(LibraryStore.remoteStatuses.value.isEmpty()); assertTrue(LibraryStore.remoteScores.value.isEmpty())
    }

    @Test fun playbackCompletionPublishesActivityFinishedStateSaveRemovalAndHistoryAsOneCommit() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.updateProgress(42, 3.0, 60, 100)
        assertEquals(60L, LibraryStore.historyFor(42)!!.positionMs)
        assertTrue(LibraryStore.markEpisodeWatched(42, 3.0, 4.0, "Next", false, 4))
        assertEquals(4.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
        assertEquals(1, WatchActivityStore.days.value.values.sum())
        val before = stored()
        assertFalse(LibraryStore.markEpisodeWatched(42, 3.0, null, null, true, 3))
        assertEquals(before, stored()); assertTrue(LocalWatchedStore.entries.value.isEmpty())
        assertTrue(LibraryStore.markEpisodeWatched(42, 4.0, null, null, true, 4))
        assertNull(LibraryStore.historyFor(42)); assertFalse(LibraryStore.isInWatchlist(42))
        assertTrue(LocalWatchedStore.isWatched(42)); assertEquals(2, WatchActivityStore.days.value.values.sum())
        val state = stored()
        assertEquals(state.watched, LocalWatchedStore.entries.value); assertEquals(state.activityDays, WatchActivityStore.days.value)
        assertFalse(LibraryStore.markEpisodeWatched(42, 4.0, null, null, true, 4)); assertEquals(state, stored())
    }

    @Test fun failedCompletionCannotPartiallyFinishUnsaveOrCountActivity() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); failReadback = true
        try { LibraryStore.markEpisodeWatched(42, 3.0, null, null, true, 3); fail("Failed completion succeeded") }
        catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
        assertEquals(before.watchlist, LibraryStore.watchlist.value)
        assertTrue(LocalWatchedStore.entries.value.isEmpty()); assertTrue(WatchActivityStore.days.value.isEmpty())
    }

    @Test fun privatePlaybackIsIgnoredButManualFinalMarkCommitsWithoutAnActivityEvent() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored()
        assertTrue(com.anilili.data.privacy.IncognitoMode.set(true))
        LibraryStore.upsertHistory(row.copy(anilistId = 43), automatic = true)
        LibraryStore.updateProgress(42, 3.0, 90, 100)
        assertFalse(LibraryStore.markEpisodeWatched(42, 3.0, null, null, true, 3))
        assertEquals(before, stored())
        LibraryStore.setEpisodeWatched(42, 3.0, true, totalEpisodes = 3)
        assertTrue(LibraryStore.historyFor(42)!!.isEpisodeWatched(3.0))
        assertTrue(LocalWatchedStore.isWatched(42)); assertFalse(LibraryStore.isInWatchlist(42))
        assertTrue(WatchActivityStore.days.value.isEmpty())
        LibraryStore.setEpisodeWatched(42, 3.0, false, totalEpisodes = 3)
        assertFalse(LibraryStore.historyFor(42)!!.isEpisodeWatched(3.0)); assertTrue(LocalWatchedStore.isWatched(42))
        database.transaction("profile") { assertEquals(30L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long) }
    }

    @Test fun originatingPlaybackTicketRejectsEveryDelayedWriterAfterProfileSwitch() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val ticket = LibraryStore.captureWriteTicket()
        profile = "other"
        try { LibraryStore.upsertHistory(row, ticket = ticket); fail("Stale start succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.updateProgress(42, 3.0, 90, 100, ticket); fail("Stale clock succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.markEpisodeWatched(42, 3.0, null, null, true, 3, ticket); fail("Stale completion succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.setEpisodeWatched(42, 3.0, true, ticket = ticket); fail("Stale manual mark succeeded") } catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
    }

    @Test fun watchlistRetryRemainsBoundedButRotatesPastFailedTitles() {
        val pending = (1..45).toList()
        assertEquals((1..40).toList(), LibraryStore.savedRetryBatch(pending, null))
        assertEquals((41..45).toList() + (1..35).toList(), LibraryStore.savedRetryBatch(pending, 40))
        assertEquals((1..40).toList(), LibraryStore.savedRetryBatch(pending, 99))
    }

    @Test fun savedChoicesAndPendingDeliveryCommitTogetherAndNegativeCatalogueIdsStayLocal() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved title", null))
        assertFalse(LibraryStore.isInWatchlist(42)); assertEquals(listOf(42), stored().pendingSavedSync)
        LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved again", null))
        assertTrue(LibraryStore.isInWatchlist(42)); assertEquals(listOf(42), stored().pendingSavedSync)
        LibraryStore.toggleWatchlist(WatchlistEntry(-7, "Local catalogue", null))
        assertTrue(LibraryStore.isInWatchlist(-7)); assertEquals(listOf(42), stored().pendingSavedSync)
        assertEquals(stored().watchlist, LibraryStore.watchlist.value)
    }

    @Test fun bulkSaveIsAwaitedAtomicAndPreservesExistingOrderAndMetadata() = runBlocking<Unit> {
        runtime.initialize(source)
        assertEquals(2, LibraryStore.importWatchlist(listOf(WatchlistEntry(43, "New", null), WatchlistEntry(42, "Losing replacement", null),
            WatchlistEntry(44, "Other", null), WatchlistEntry(43, "Duplicate", null))))
        assertEquals(listOf(43, 44, 42), LibraryStore.watchlist.value.map { it.anilistId })
        assertEquals("Saved title", LibraryStore.watchlist.value.last().title)
        assertEquals(listOf(43, 44), stored().pendingSavedSync)
        val before = stored(); failReadback = true
        try { LibraryStore.importWatchlist(listOf(WatchlistEntry(45, "Not committed", null))); fail("Failed import succeeded") }
        catch (_: IOException) { }
        failReadback = false; assertEquals(before, stored()); assertEquals(before.watchlist, LibraryStore.watchlist.value)
    }

    @Test fun savedChoiceCannotPublishBeforeCommitOrFollowADifferentProfile() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); failReadback = true
        try { LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved", null)); fail("Failed save succeeded") }
        catch (_: IOException) { }
        failReadback = false; assertEquals(before, stored()); assertEquals(before.watchlist, LibraryStore.watchlist.value)
        val ticket = LibraryStore.captureWriteTicket(); profile = "other"
        try { LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved", null), ticket); fail("Stale save succeeded") }
        catch (_: StaleAccountScopeException) { }
        try { LibraryStore.importWatchlist(listOf(WatchlistEntry(45, "Not committed", null)), ticket); fail("Stale import succeeded") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored())
    }

    @Test fun leavingAccountCommitsAllTrackerCleanupAndRetainsLocalProgressSavesAndLists() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.upsertHistory(row.copy(anilistId = 43, fromRemote = true))
        LibraryStore.updateRemoteStatus(44, "CURRENT"); LibraryStore.updateRemoteScore(44, 8)
        LibraryStore.toggleWatchlist(WatchlistEntry(45, "Pending save", null))
        val before = stored(); assertEquals(listOf(45), before.pendingSavedSync)
        LibraryStore.clearRemoteLibrary()
        val state = stored()
        assertEquals(listOf(42), state.history.map { it.anilistId }); assertEquals(before.watchlist, state.watchlist)
        assertEquals(before.customLists, state.customLists); assertEquals(listOf("Keep"), state.customListOps.creates)
        assertTrue(state.remoteStatuses.isEmpty()); assertTrue(state.remoteScores.isEmpty()); assertTrue(state.pendingSavedSync.isEmpty())
        assertEquals(state.history, LibraryStore.history.value); assertTrue(LibraryStore.remoteStatuses.value.isEmpty())
        assertTrue(LibraryStore.remoteScores.value.isEmpty())
        database.transaction("profile") { assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-43:unit:legacy-episode:3")) }
    }

    @Test fun failedOrStaleAccountCleanupCannotPublishAnEmptySnapshot() = runBlocking<Unit> {
        runtime.initialize(source); LibraryStore.updateRemoteStatus(44, "CURRENT")
        val before = stored(); failReadback = true
        try { LibraryStore.clearRemoteLibrary(); fail("Failed account cleanup succeeded") } catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(mapOf(44 to "CURRENT"), LibraryStore.remoteStatuses.value)
        val ticket = LibraryStore.captureWriteTicket(); profile = "other"
        try { LibraryStore.clearRemoteLibrary(ticket); fail("Stale account cleanup succeeded") } catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
    }

    @Test fun compatibilityWritersCannotPublishAheadOfTheNativeOwnerOrWriteTheRecoveryPreferences() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val original = prefs.all.toMap()
        try { LibraryStore.toggleWatchlistLegacy(WatchlistEntry(42, "No", null)); fail("Compatibility save ran") }
        catch (_: IllegalStateException) { }
        try { CustomListStore.onAccountLeft(); fail("Compatibility list cleanup ran") } catch (_: IllegalStateException) { }
        try { LocalWatchedStore.markFinished(42, "No", null, 3); fail("Compatibility completion ran") } catch (_: IllegalStateException) { }
        try { WatchActivityStore.recordEpisode(row, 3.0); fail("Compatibility activity ran") } catch (_: IllegalStateException) { }
        assertEquals(before, stored()); assertEquals(original, prefs.all)
        assertEquals(before.watchlist, LibraryStore.watchlist.value); assertEquals(before.customLists, CustomListStore.lists.value)
        assertEquals(before.watched, LocalWatchedStore.entries.value); assertEquals(before.activityDays, WatchActivityStore.days.value)
    }

    @Test fun confirmedDeletionPublishesCacheScoreSaveHistoryAndIntentCleanupOnce() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.updateRemoteStatus(42, "CURRENT"); LibraryStore.updateRemoteScore(42, 8)
        LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved", null)); LibraryStore.toggleWatchlist(WatchlistEntry(42, "Saved", null))
        assertEquals(listOf(42), stored().pendingSavedSync)
        val count = publications
        LibraryStore.confirmRemoteListChange(42, null)
        val state = stored()
        assertEquals(count + 1, publications)
        assertTrue(state.history.isEmpty()); assertTrue(state.watchlist.isEmpty())
        assertTrue(state.remoteStatuses.isEmpty()); assertTrue(state.remoteScores.isEmpty()); assertTrue(state.pendingSavedSync.isEmpty())
        assertTrue(state.watched.isEmpty()); assertTrue(state.activityDays.isEmpty())
        database.transaction("profile") { assertEquals(30L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long) }
    }

    @Test fun failedOrStaleConfirmedMoveCannotPublishPartialCleanup() = runBlocking<Unit> {
        runtime.initialize(source); LibraryStore.updateRemoteStatus(42, "CURRENT"); LibraryStore.updateRemoteScore(42, 8)
        val before = stored(); val count = publications; failReadback = true
        try { LibraryStore.confirmRemoteListChange(42, "COMPLETED"); fail("Failed move succeeded") } catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(count, publications)
        assertEquals(before.history, LibraryStore.history.value); assertEquals(before.watchlist, LibraryStore.watchlist.value)
        assertEquals(mapOf(42 to "CURRENT"), LibraryStore.remoteStatuses.value)
        val ticket = LibraryStore.captureWriteTicket(); profile = "other"
        try { LibraryStore.confirmRemoteListChange(42, "COMPLETED", ticket); fail("Stale move succeeded") } catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored()); assertEquals(count, publications)
    }

    @Test fun confirmedDeletionCannotBeResurrectedByPendingCustomListAdds() = runBlocking<Unit> {
        runtime.initialize(source)
        CustomListStore.setMember("Keep", WatchlistEntry(42, "Remove", null), true)
        CustomListStore.setMember("Keep", WatchlistEntry(43, "Retain", null), true)
        val before = stored()
        assertTrue(42 in before.customListOps.adds.getValue("keep"))
        LibraryStore.confirmRemoteListChange(42, null)
        val state = stored()
        assertEquals(listOf(43), state.customLists.single().entries.map { it.anilistId })
        assertEquals(listOf(43), state.customListOps.adds.getValue("keep"))
        assertEquals(state.customLists, CustomListStore.lists.value)
        assertEquals(before.customLists.single().createdAt, state.customLists.single().createdAt)
        database.close(); database = MediaDatabase(context, name)
        assertEquals(state, stored())
    }

    @Test fun planningAndWatchingMovesKeepOnlyTheirAppropriateLocalRowsWithoutPlaybackActivity() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.confirmRemoteListChange(42, "PLANNING", planningEntry = WatchlistEntry(42, "Should keep richer saved card", null))
        assertEquals("Saved title", LibraryStore.watchlist.value.single().title); assertNull(LibraryStore.historyFor(42))
        LibraryStore.restoreHistory(listOf(row))
        LibraryStore.confirmRemoteListChange(42, "REPEATING")
        assertEquals(listOf(row), LibraryStore.history.value); assertFalse(LibraryStore.isInWatchlist(42))
        LibraryStore.confirmRemoteListChange(43, "PLANNING", planningEntry = WatchlistEntry(43, "New planned title", null))
        assertTrue(LibraryStore.isInWatchlist(43)); assertEquals(mapOf(42 to "REPEATING", 43 to "PLANNING"), LibraryStore.remoteStatuses.value)
        assertTrue(WatchActivityStore.days.value.isEmpty()); assertTrue(LocalWatchedStore.entries.value.isEmpty())
    }

    @Test fun providerOperationsWaitForThePreviousRequestsNativePublication() = runBlocking<Unit> {
        com.anilili.data.auth.SecureTokenStore(context).save("fixture-operation-owner")
        AuthManager.init(context)
        val release = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        try {
            runtime.initialize(source)
            val ticket = LibraryStore.captureWriteTicket()
            val first = async(start = CoroutineStart.UNDISPATCHED) { LibraryStore.accountRequest(ticket) {
                entered.complete(Unit); release.await(); LibraryStore.confirmRemoteListChange(42, "COMPLETED", ticket)
            } }
            entered.await()
            val next = async(start = CoroutineStart.UNDISPATCHED) { LibraryStore.accountRequest(ticket) {
                assertEquals("COMPLETED", LibraryStore.remoteStatuses.value[42])
                assertFalse(LibraryStore.isInWatchlist(42)); assertNull(LibraryStore.historyFor(42))
            } }
            assertFalse(next.isCompleted)
            release.complete(Unit); first.await(); next.await()
        } finally {
            release.complete(Unit)
            com.anilili.data.auth.SecureTokenStore(context).clear(); AuthManager.init(context)
        }
    }

    @Test fun confirmedProgressCacheAndFinalRowCleanupPublishTogetherAndRespectNewerRewatches() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.confirmRemoteProgress(42, "COMPLETED", 2)
        assertEquals(listOf(row), LibraryStore.history.value)
        val count = publications
        LibraryStore.confirmRemoteProgress(42, "COMPLETED", 3)
        assertEquals(count + 1, publications)
        assertNull(LibraryStore.historyFor(42)); assertEquals("COMPLETED", LibraryStore.remoteStatuses.value[42])
        assertTrue(LocalWatchedStore.entries.value.isEmpty()); assertTrue(WatchActivityStore.days.value.isEmpty())
        database.transaction("profile") { assertEquals(30L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long) }
    }

    @Test fun failedProgressAcknowledgmentDoesNotLeaveAHalfUpdatedCache() = runBlocking<Unit> {
        runtime.initialize(source); LibraryStore.updateRemoteStatus(42, "CURRENT")
        val before = stored(); val count = publications; failReadback = true
        try { LibraryStore.confirmRemoteProgress(42, "COMPLETED", 3); fail("Failed acknowledgment succeeded") } catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(count, publications)
        assertEquals("CURRENT", LibraryStore.remoteStatuses.value[42]); assertEquals(before.history, LibraryStore.history.value)
    }

    @Test fun confirmedProgressAndDurableAckRollbackOrPublishTogetherWithoutConsumingTheOtherProvider() = runBlocking<Unit> {
        com.anilili.data.auth.SecureTokenStore(context).save("fixture-durable-progress-owner")
        AuthManager.init(context)
        try {
            runtime.initialize(source)
            val tracker = requireNotNull(AccountService.captureSession())
            val first = LegacyTrackerTarget(tracker.service, tracker.key)
            val second = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
            val eventId = runtime.mutate { account -> queueLegacyProgress(account, 42, "legacy-episode:3", 3, 3, listOf(first, second)) }!!
            val ticket = LibraryStore.captureWriteTicket()!!
            val delivery = LibraryStore.queuedProgress(eventId, ticket)!!
            val before = stored(); val count = publications
            failReadback = true
            try { LibraryStore.confirmRemoteProgress(42, "COMPLETED", 3, ticket, delivery); fail("Failed ACK succeeded") } catch (_: IOException) { }
            failReadback = false
            assertEquals(before, stored()); assertEquals(count, publications)
            assertEquals(delivery, LibraryStore.queuedProgress(eventId, ticket))
            LibraryStore.confirmRemoteProgress(42, "COMPLETED", 3, ticket, delivery)
            assertNull(LibraryStore.queuedProgress(eventId, ticket))
            assertNull(LibraryStore.historyFor(42)); assertEquals("COMPLETED", LibraryStore.remoteStatuses.value[42])
            database.transaction("profile") { assertNotNull(legacyProgressDelivery(eventId, second)) }
        } finally {
            com.anilili.data.auth.SecureTokenStore(context).clear(); AuthManager.init(context)
        }
    }

    private suspend fun <T> withBothCompletionChoices(action: suspend () -> T): T {
        val states = listOf("_autoSyncAniList", "_aniListCompletion", "_malCompletion").map {
            org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<Boolean>>(
                com.anilili.data.settings.SettingsStore::class.java, it)
        }
        val before = states.map { it.value }; states.forEach { it.value = true }
        return try { action() } finally { states.zip(before).forEach { (state, value) -> state.value = value } }
    }

    @Test fun liveThresholdQueuesAniList() = runBlocking<Unit> {
        withBothCompletionChoices {
            val store = com.anilili.data.auth.SecureTokenStore(context)
            store.save("fixture-anilist-threshold")
            AuthManager.init(context)
            try {
                runtime.initialize(source)
                val ticket = requireNotNull(LibraryStore.captureWriteTicket())
                val session = requireNotNull(AccountService.captureSession(AccountService.ANILIST))
                val target = LegacyTrackerTarget(session.service, session.key)
                val clock = EpisodeResume(80_000, 100_000)
                LibraryStore.updateProgress(42, 3.0, 79_999, clock.durationMs, ticket)
                assertTrue(eligibleLegacyEpisodeProgress(3.0, clock.positionMs, clock.durationMs, 80))
                assertTrue(LibraryStore.markEpisodeWatched(42, 3.0, 4.0, "Next", false, 12, ticket, playbackClock = clock))
                // The delayed periodic save can no longer change this completed unit.
                LibraryStore.updateProgress(42, 3.0, clock.positionMs, clock.durationMs, ticket)
                assertEquals(4.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
                database.transaction(profile) {
                    assertEquals(listOf(3), pendingLegacyProgress(target).map { it.event.progress })
                }
            } finally { store.clear(); AuthManager.init(context) }
        }
    }

    @Test fun actualFacadeFansOutOneCompletionAndSecondaryFailureOrAckNeverChangesThePrimaryCacheOrPhysicalClock() = runBlocking<Unit> {
        withBothCompletionChoices {
            val aniStore = com.anilili.data.auth.SecureTokenStore(context)
            val malStore = com.anilili.data.auth.SecureTokenStore(context, com.anilili.data.auth.SecureTokenStore.KEY_MAL_TOKENS)
            aniStore.save("fixture-dual-anilist")
            malStore.save(storageJson.encodeToString(com.anilili.data.auth.MalTokens("fixture-dual-mal", "fixture-dual-refresh",
                System.currentTimeMillis() + 3_600_000)))
            AuthManager.init(context); MalAuthManager.init(context, client)
            try {
                runtime.initialize(source)
                val ticket = LibraryStore.captureWriteTicket()!!
                val ani = AccountService.captureSession(AccountService.ANILIST)!!
                val mal = AccountService.captureSession(AccountService.MAL)!!
                LibraryStore.updateProgress(42, 3.0, 90_000, 100_000, ticket)
                assertTrue(LibraryStore.markEpisodeWatched(42, 3.0, 4.0, "Next", false, 12, ticket))
                val targets = listOf(ani, mal).map { LegacyTrackerTarget(it.service, it.key) }
                val deliveries = database.transaction(profile) {
                    assertEquals(1, animeLocalRoleRows("progress-event").size)
                    targets.map { pendingLegacyProgress(it).single() }
                }
                val revision = LibraryStore.primaryProgressRevision.value
                assertEquals(deliveries[0].event.id, deliveries[1].event.id)
                LibraryStore.accountRequest(ticket, targetSession = mal) {
                    LibraryStore.retainProgress(deliveries[1], ticket, LegacyDeliveryState.UNMAPPED)
                }
                LibraryStore.accountRequest(ticket, targetSession = ani) {
                    LibraryStore.confirmRemoteProgress(42, null, 3, ticket, deliveries[0])
                }
                assertEquals(revision + 1, LibraryStore.primaryProgressRevision.value)
                assertNull(LibraryStore.queuedProgress(deliveries[0].event.id, ticket, ani))
                val blocked = LibraryStore.queuedProgress(deliveries[1].event.id, ticket, mal)!!
                assertEquals(LegacyDeliveryState.UNMAPPED, blocked.state)
                val beforeClock = LibraryStore.history.value
                val beforeCache = LibraryStore.remoteStatuses.value
                LibraryStore.accountRequest(ticket, targetSession = mal) { LibraryStore.retainProgress(blocked, ticket) }
                val retried = LibraryStore.queuedProgress(blocked.event.id, ticket, mal)!!
                LibraryStore.accountRequest(ticket, targetSession = mal) {
                    LibraryStore.confirmRemoteProgress(42, "COMPLETED", 12, ticket, retried)
                }
                assertEquals(revision + 1, LibraryStore.primaryProgressRevision.value)
                assertEquals(beforeClock, LibraryStore.history.value); assertEquals(beforeCache, LibraryStore.remoteStatuses.value)
                assertEquals(4.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
                database.transaction(profile) { assertTrue(animeLocalRoleRows("progress-event").isEmpty()) }
            } finally { aniStore.clear(); malStore.clear(); AuthManager.init(context); MalAuthManager.init(context, client) }
        }
    }

    @Test fun disconnectingOneProviderKeepsTheOthersOriginalDeliveryAndNeverImportsGuestSavedChoices() = runBlocking<Unit> {
        withBothCompletionChoices {
            val aniStore = com.anilili.data.auth.SecureTokenStore(context)
            val malStore = com.anilili.data.auth.SecureTokenStore(context, com.anilili.data.auth.SecureTokenStore.KEY_MAL_TOKENS)
            aniStore.save("fixture-disconnect-anilist")
            malStore.save(storageJson.encodeToString(com.anilili.data.auth.MalTokens("fixture-disconnect-mal", "fixture-disconnect-refresh",
                System.currentTimeMillis() + 3_600_000)))
            AuthManager.init(context); MalAuthManager.init(context, client)
            try {
                runtime.initialize(source)
                val first = LibraryStore.captureWriteTicket()!!
                val mal = AccountService.captureSession(AccountService.MAL)!!
                LibraryStore.setEpisodeWatched(42, 3.0, true, totalEpisodes = 12, ticket = first)
                val target = LegacyTrackerTarget(mal.service, mal.key)
                val event = database.transaction(profile) { pendingLegacyProgress(target).single() }
                com.anilili.data.auth.AccountAdoption.logout(AccountService.ANILIST)
                mal.requireCurrent(); assertNull(AccountService.captureSession(AccountService.ANILIST))
                val current = LibraryStore.captureWriteTicket()!!
                assertEquals(event, LibraryStore.queuedProgress(event.event.id, current, mal))
                database.transaction(profile) { assertTrue(legacyLibraryState().pendingSavedSync.isEmpty()) }
                LibraryStore.accountRequest(current, targetSession = mal) { LibraryStore.confirmRemoteProgress(42, "CURRENT", 3, current, event) }
                assertNull(LibraryStore.queuedProgress(event.event.id, current, mal))
            } finally { aniStore.clear(); malStore.clear(); AuthManager.init(context); MalAuthManager.init(context, client) }
        }
    }

    @Test fun adoptingAniListKeepsAnExistingMalLoginAndGuestClocksWithoutAutomaticallyUploadingGuestLists() = runBlocking<Unit> {
        withBothCompletionChoices {
            val aniStore = com.anilili.data.auth.SecureTokenStore(context)
            val malStore = com.anilili.data.auth.SecureTokenStore(context, com.anilili.data.auth.SecureTokenStore.KEY_MAL_TOKENS)
            aniStore.clear()
            malStore.save(storageJson.encodeToString(com.anilili.data.auth.MalTokens("fixture-existing-mal", "fixture-existing-refresh",
                System.currentTimeMillis() + 3_600_000)))
            AuthManager.init(context); MalAuthManager.init(context, client)
            val aniConsent = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<Boolean>>(
                com.anilili.data.settings.SettingsStore::class.java, "_aniListCompletion")
            aniConsent.value = false
            try {
                runtime.initialize(source)
                val before = LibraryStore.history.value
                val mal = AccountService.captureSession(AccountService.MAL)!!
                com.anilili.data.auth.AccountAdoption.adoptAniList("fixture-new-anilist")
                mal.requireCurrent(); assertEquals(mal, AccountService.captureSession(AccountService.MAL))
                assertNotNull(AccountService.captureSession(AccountService.ANILIST))
                assertEquals(before, LibraryStore.history.value); assertFalse(com.anilili.data.settings.SettingsStore.aniListCompletion.value)
                database.transaction(profile) {
                    assertTrue(legacyLibraryState().pendingSavedSync.isEmpty())
                    assertTrue(animeLocalRoleRows("progress-event").isEmpty())
                }
            } finally { aniStore.clear(); malStore.clear(); AuthManager.init(context); MalAuthManager.init(context, client) }
        }
    }

    @Test fun countCorrectionSupersedesOnlyEarlierEventsForThisTitleAndLogin() = runBlocking<Unit> {
        com.anilili.data.auth.SecureTokenStore(context).save("fixture-explicit-correction-owner")
        AuthManager.init(context)
        try {
            runtime.initialize(source)
            val ticket = requireNotNull(LibraryStore.captureWriteTicket())
            val tracker = requireNotNull(AccountService.captureSession())
            val first = LegacyTrackerTarget(tracker.service, tracker.key)
            val second = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
            suspend fun queue(id: Int, episode: Int) = runtime.mutate { account ->
                queueLegacyProgress(account, id, "legacy-episode:$episode", episode, 12, listOf(first, second))
            }!!
            val older = queue(42, 8)
            val other = queue(43, 2)
            try {
                LibraryStore.correctEpisodeCount(42, ticket) { throw IOException() }
                fail("Failed correction succeeded")
            } catch (_: IOException) { }
            assertNotNull(runtime.inspect { legacyProgressDelivery(older, first) })
            lateinit var newer: String
            LibraryStore.correctEpisodeCount(42, ticket) { newer = queue(42, 9) }
            runtime.inspect {
                assertNull(legacyProgressDelivery(older, first))
                assertNotNull(legacyProgressDelivery(older, second))
                assertNotNull(legacyProgressDelivery(other, first))
                assertNotNull(legacyProgressDelivery(newer, first))
            }
        } finally {
            com.anilili.data.auth.SecureTokenStore(context).clear(); AuthManager.init(context)
        }
    }

    @Test fun explicitAccountDeletionSupersedesOlderAutomaticProgressForOnlyThatLogin() = runBlocking<Unit> {
        com.anilili.data.auth.SecureTokenStore(context).save("fixture-explicit-removal-owner")
        AuthManager.init(context)
        try {
            runtime.initialize(source)
            val tracker = requireNotNull(AccountService.captureSession())
            val first = LegacyTrackerTarget(tracker.service, tracker.key)
            val second = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
            val eventId = runtime.mutate { account -> queueLegacyProgress(account, 42, "legacy-episode:3", 3, 3, listOf(first, second)) }!!
            LibraryStore.confirmRemoteListChange(42, null)
            database.transaction("profile") {
                assertNull(legacyProgressDelivery(eventId, first)); assertNotNull(legacyProgressDelivery(eventId, second))
                assertEquals(1, animeLocalRoleRows("progress-event").size)
            }
        } finally {
            com.anilili.data.auth.SecureTokenStore(context).clear(); AuthManager.init(context)
        }
    }
}
