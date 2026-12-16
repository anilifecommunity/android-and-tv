package com.anilili.data.library

import android.app.Application
import android.content.Context
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.model.Media
import com.anilili.data.model.MediaListEntry
import com.anilili.data.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LocalWatchedRuntimeIntegrationTest {
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private var profile = "profile"
    private val name = "local-watched-runtime.db"
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("watched-recovery", Context.MODE_PRIVATE)
    private val client = OkHttpClient()
    private val mark = WatchedEntry(42, "Title", null, "TV", 77, 12, 50)
    private val history = HistoryEntry(42, "Title", null, 3.0, provider = "chosen", category = "sub", positionMs = 30, durationMs = 1000, updatedAt = 20)
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        AuthManager.init(context); MalAuthManager.init(context, client)
        assertTrue(prefs.edit().clear().putString("local_watched", "original recovery input").commit())
        runtime = LegacyLibraryRuntime(database, { profile }, { state ->
            LocalWatchedStore.acceptCommitted(state); WatchActivityStore.acceptCommitted(state)
        })
        LocalWatchedStore.init(prefs, runtime)
    }
    @After fun close() {
        LocalWatchedStore.init(prefs)
        database.close(); context.deleteDatabase(name)
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
    }
    private suspend fun seed(watched: List<WatchedEntry> = emptyList()) {
        runtime.initialize(LegacyMediaSnapshot(mapOf(
            "history" to storageJson.encodeToString(listOf(history)),
            "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Title", null, addedAt = 10))),
            "local_watched" to storageJson.encodeToString(watched),
        )))
    }
    private suspend fun stored() = database.transaction("profile") { legacyLibraryState() }

    @Test fun manualTitleMarkCommitsSaveAndContinueRemovalWithoutPlaybackActivityOrClockLoss() = runBlocking<Unit> {
        seed(); val before = prefs.all.toMap()
        LocalWatchedStore.setWatched(mark, true)
        val committed = stored()
        assertEquals(listOf(42), LocalWatchedStore.ids().toList()); assertEquals(committed.watched, LocalWatchedStore.entries.value)
        assertTrue(committed.history.isEmpty()); assertTrue(committed.watchlist.isEmpty())
        assertTrue(WatchActivityStore.days.value.isEmpty()); assertTrue(committed.activityDays.isEmpty())
        database.transaction("profile") { assertEquals(30L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long) }
        val revision = database.changes.value
        LocalWatchedStore.setWatched(mark, true); assertEquals(revision, database.changes.value)
        LocalWatchedStore.setWatched(mark, false); assertFalse(LocalWatchedStore.isWatched(42))
        assertEquals(before, prefs.all)
    }

    @Test fun backupImportUsesTheSameOwnerButKeepsItsHistoryAndSave() = runBlocking<Unit> {
        seed()
        assertEquals(1, LocalWatchedStore.importEntries(listOf(mark)))
        val state = stored()
        assertEquals(listOf(history), state.history); assertEquals(42, state.watchlist.single().anilistId)
        assertEquals(listOf(mark), LocalWatchedStore.entries.value)
        assertEquals(0, LocalWatchedStore.importEntries(listOf(mark.copy(watchedAt = 100))))
        assertEquals(listOf(mark), LocalWatchedStore.entries.value)
    }

    @Test fun alreadyConfirmedAccountMarkSettlesOnDiskWhileCatalogueOnlyMarkStaysLocal() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        secure.save("fixture-approved-watched-owner"); AuthManager.init(context)
        try {
        val native = mark.copy(anilistId = -42, title = "Local catalogue")
        seed(listOf(mark, native))
        val login = requireNotNull(AuthManager.session())
        database.transaction(profile) { approveLocalWatchedUpload(accountScope(), LegacyTrackerTarget(login.service, login.key), listOf(mark)) }
        LocalWatchedStore.deliverToAccount(AccountService.ANILIST,
            listOf(MediaListEntry(status = "COMPLETED", updatedAt = 100, media = Media(42))))
        withTimeout(5000) { LocalWatchedStore.entries.first { rows -> rows.none { it.anilistId == 42 } } }
        assertEquals(listOf(native), stored().watched); assertEquals(listOf(native), LocalWatchedStore.entries.value)
        assertEquals(listOf(history), stored().history)
        } finally { secure.clear(); AuthManager.init(context) }
    }

    @Test fun anUnapprovedGuestMarkIsNotUploadedOrSettledByAConnectedAccountsRefresh() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        secure.save("fixture-unapproved-watched-owner"); AuthManager.init(context)
        try {
            seed(listOf(mark))
            val before = stored()
            LocalWatchedStore.deliverToAccount(AccountService.ANILIST,
                listOf(MediaListEntry(status = "COMPLETED", updatedAt = 100, media = Media(42))))
            val owner = org.robolectric.util.ReflectionHelpers.getStaticField<CoroutineScope>(LocalWatchedStore::class.java, "scope")
            withTimeout(5000) { owner.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
            assertEquals(before, stored()); assertEquals(listOf(mark), LocalWatchedStore.entries.value)
        } finally { secure.clear(); AuthManager.init(context) }
    }

    @Test fun invalidMarkRollsBackEveryRelatedRowAndPublishesNoNewMark() = runBlocking<Unit> {
        seed(); val before = stored(); val revision = database.changes.value
        try { LocalWatchedStore.setWatched(mark.copy(averageScore = 101), true); fail("Invalid mark committed") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(revision, database.changes.value)
        assertTrue(LocalWatchedStore.entries.value.isEmpty())
    }

    @Test fun delayedWatchedButtonCannotUseTheNextProfilesStorage() = runBlocking<Unit> {
        seed(); val ticket = LocalWatchedStore.captureWriteTicket(); val before = stored()
        profile = "other"
        try { LocalWatchedStore.setWatched(mark, true, ticket); fail("Delayed button wrote to another profile") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"
        assertEquals(before, stored()); assertTrue(LocalWatchedStore.entries.value.isEmpty())
    }
}
