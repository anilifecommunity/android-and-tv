package com.anilili.data.library

import android.app.Application
import com.anilili.data.auth.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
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
class SimklIntentRuntimeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "simkl-intent-runtime.db"
    private val client = OkHttpClient()
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private lateinit var savedSync: kotlinx.coroutines.flow.MutableStateFlow<Boolean>
    private var originalSavedSync = true
    private val profile get() = Profiles.storageProfileId
    private val secure get() = SecureTokenStore(context, SecureTokenStore.KEY_SIMKL_TOKENS)
    private val target get() = LegacyTrackerTarget(LegacyProgressService.SIMKL, requireNotNull(SimklAuthManager.session()).key)
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        AuthManager.init(context); MalAuthManager.init(context, client)
        com.anilili.data.privacy.IncognitoMode.init(context)
        assertTrue(com.anilili.data.privacy.IncognitoMode.set(false))
        savedSync = org.robolectric.util.ReflectionHelpers.getStaticField(com.anilili.data.settings.SettingsStore::class.java, "_syncSavedToAniList")
        originalSavedSync = savedSync.value; savedSync.value = true
        secure.save(storageJson.encodeToString(SimklTokens("fixture-access", "fixture-refresh",
            System.currentTimeMillis() + 3_600_000, sessionId = "fixture-explicit-intents")))
        SimklAuthManager.init(context, client)
        runtime = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted)
        LibraryStore.init(context, runtime); runtime.initialize(LegacyMediaSnapshot(emptyMap()))
    }
    @After fun close() {
        savedSync.value = originalSavedSync
        secure.clear(); SimklAuthManager.init(context, client)
        LibraryStore.init(context); database.close(); context.deleteDatabase(name)
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow()
    }
    private suspend fun choices() = database.transaction(profile) { pendingLegacyTrackerIntents(target, includeBlocked = true) }

    @Test fun actualSaveTogglesPersistOnlyTheLatestChoiceAndAStaleAckCannotConsumeIt() = runBlocking<Unit> {
        val ticket = requireNotNull(LibraryStore.captureWriteTicket())
        LibraryStore.toggleWatchlist(WatchlistEntry(42, "Chosen title", null), ticket)
        val old = choices().single(); assertEquals("true", old.value); assertTrue(LibraryStore.isInWatchlist(42))
        LibraryStore.toggleWatchlist(WatchlistEntry(42, "Chosen title", null), ticket)
        val latest = choices().single(); assertEquals("false", latest.value); assertFalse(LibraryStore.isInWatchlist(42))
        assertNotEquals(old.id, latest.id); assertFalse(LibraryStore.settleSimklIntent(old, ticket))
        runtime.changeTracker {}
        assertEquals(latest, LibraryStore.queuedSimklIntent(latest.id, target.identity, ticket))
        assertTrue(LibraryStore.settleSimklIntent(latest, ticket, LegacyIntentState.UNMAPPED))
        assertEquals(LegacyIntentState.UNMAPPED, choices().single().state)
    }

    @Test fun aFailedProviderRequestLeavesAPreparedChoiceAndOldRequestAuthorityCannotCreateAnother() = runBlocking<Unit> {
        val ticket = requireNotNull(LibraryStore.captureWriteTicket())
        var prepared: PreparedTrackerIntent? = null
        try {
            LibraryStore.accountRequest(ticket) {
                prepared = LibraryStore.prepareSimklIntent(42, "status", "DROPPED")
                throw IOException("Fixture provider refused the request")
            }
            fail("Provider failure became success")
        } catch (_: IOException) {}
        assertNotNull(prepared); assertEquals(LegacyIntentState.PREPARED, choices().single().state)
        runtime.changeTracker {}
        try {
            withContext(LibraryRequestContext(ticket)) { LibraryStore.prepareSimklIntent(43, "remove", "") }
            fail("Old native request queued a new choice")
        } catch (_: StaleAccountScopeException) {}
        try { LibraryStore.activateSimklIntent(prepared); fail("Old provider callback activated current delivery") }
        catch (_: StaleAccountScopeException) {}
        assertEquals(listOf(prepared!!.intent), choices())
    }

    @Test fun anActualConfirmedChoiceActivatesAndSupersedesOnlySimklsOlderCompletionTarget() = runBlocking<Unit> {
        val first = LegacyTrackerTarget(AccountService.ANILIST, "b".repeat(64))
        database.transaction(profile) { queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target, first)) }
        val prepared = LibraryStore.accountRequest { requireNotNull(LibraryStore.prepareSimklIntent(42, "status", "DROPPED")) }
        LibraryStore.activateSimklIntent(prepared)
        database.transaction(profile) {
            assertEquals(LegacyIntentState.PENDING, pendingLegacyTrackerIntents(target).single().state)
            assertTrue(pendingLegacyProgress(target, includeBlocked = true).isEmpty())
            assertEquals(1, pendingLegacyProgress(first).size); assertEquals(1, animeLocalRoleRows("progress-event").size)
        }
    }

    @Test fun aManualWholeTitleMarkWithSimklAloneCommitsAChoiceWithoutInventingAnEpisodeEvent() = runBlocking<Unit> {
        LocalWatchedStore.setWatched(WatchedEntry(42, "Manually finished", null, episodes = 12), true)
        assertTrue(LocalWatchedStore.isWatched(42))
        val completed = choices().single(); assertEquals("status", completed.operation); assertEquals("COMPLETED", completed.value)
        database.transaction(profile) { assertTrue(animeLocalRoleRows("progress-event").isEmpty()) }
        LocalWatchedStore.setWatched(WatchedEntry(42, "Manually finished", null, episodes = 12), false)
        assertFalse(LocalWatchedStore.isWatched(42)); assertEquals("CURRENT", choices().single().value)
        assertNotEquals(completed.id, choices().single().id)
    }
}
