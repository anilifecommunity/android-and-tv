package com.anilili.data.library

import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.content.Intent
import com.anilili.data.AppGraph
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.*
import com.anilili.ui.nav.Routes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers

class OwnedWatchNextProvider : ContentProvider() {
    val rows = linkedMapOf<Long, ContentValues>()
    var rejectNext = false
    var entered: CountDownLatch? = null
    var release: CountDownLatch? = null
    private var next = 1L
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        if (rejectNext) { rejectNext = false; throw IllegalStateException("Fixture launcher unavailable") }
        entered?.countDown()
        check(release?.await(5, TimeUnit.SECONDS) != false)
        val id = next++; rows[id] = ContentValues(requireNotNull(values)); return ContentUris.withAppendedId(uri, id)
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = ContentUris.parseId(uri); if (id !in rows) return 0
        rows[id] = ContentValues(requireNotNull(values)); return 1
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], manifest = Config.NONE, application = Application::class)
class WatchNextOwnershipTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private lateinit var provider: OwnedWatchNextProvider
    private val first = HistoryEntry(42, "Series", null, 2.5, provider = "chosen", category = "dub", positionMs = 30_000, durationMs = 100_000)
    @Before fun open() = runBlocking<Unit> {
        ReflectionHelpers.setField(Profiles, "prefs", null)
        context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit(); Profiles.init(context)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        context.getDatabasePath("watch-next-owned.db").parentFile!!.mkdirs(); database = MediaDatabase(context, "watch-next-owned.db")
        runtime = LegacyLibraryRuntime(database, { Profiles.storageProfileId }, LibraryStore::acceptCommitted)
        LibraryStore.init(context, runtime); runtime.initialize(LegacyMediaSnapshot(emptyMap()))
        runtime.mutate(runtime.capture()) { account -> upsertLegacyHistory(account, first, false, false) }
        provider = OwnedWatchNextProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = "android.media.tv" })
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        AppGraph.refreshIsTv(true); WatchNextManager.removeAll(context)
    }
    @After fun close() = runBlocking<Unit> {
        provider.release?.countDown(); WatchNextManager.removeAll(context); AppGraph.refreshIsTv(false)
        LibraryStore.init(context); database.close(); context.deleteDatabase("watch-next-owned.db")
        ReflectionHelpers.setField(Profiles, "prefs", null)
    }
    private suspend fun send(entry: HistoryEntry, profile: String = "default", validate: suspend () -> Unit = {}) =
        WatchNextManager.reconcile(context, profile, listOf(entry), emptyList(), false, validate)

    @Test @Config(sdk = [22]) fun unsupportedPlatformKeepsNativeHistoryWithoutIncompleteLauncherRows() = runBlocking<Unit> {
        val entry = LibraryStore.historyFor(42)!!
        send(entry)
        assertTrue(provider.rows.isEmpty())
        assertTrue(context.getSharedPreferences("anilili_watch_next", Context.MODE_PRIVATE).all.isEmpty())
        assertEquals(entry, LibraryStore.historyFor(42))
    }

    @Test fun originalProfileAndNativeValidationCoverTheRealLauncherEffectAndIntent() = runBlocking<Unit> {
        val entry = LibraryStore.historyFor(42)!!
        try { send(entry, "other"); fail("Other profile published") } catch (_: IllegalStateException) {}
        try { send(entry) { throw StaleAccountScopeException() }; fail("Retired ticket published") } catch (_: StaleAccountScopeException) {}
        assertTrue(provider.rows.isEmpty())
        send(entry) { LibraryStore.requireOriginalAccount(runtime.capture()) }
        val values = provider.rows.values.single()
        val intent = Intent.parseUri(values.getAsString("intent_uri"), Intent.URI_INTENT_SCHEME)
        assertEquals("default", intent.getStringExtra(Routes.EXTRA_PROFILE))
        assertEquals(Routes.watch(42, "chosen", "dub", "2.5"), intent.getStringExtra(Routes.EXTRA_ROUTE))
        assertEquals(30_000, requireNotNull(values.getAsInteger("last_playback_position_millis")).toInt())
    }

    @Test fun queuedOldPublishAndClearCannotReplaceOrDeleteTheNewCurrentClock() = runBlocking<Unit> {
        val old = LibraryStore.historyFor(42)!!
        runtime.mutate(runtime.capture()) { account -> upsertLegacyHistory(account, first.copy(positionMs = 65_000), false, false) }
        send(old); assertTrue(provider.rows.isEmpty())
        send(LibraryStore.historyFor(42)!!)
        WatchNextManager.reconcile(context, "default", emptyList(), listOf(42), true) { }
        assertEquals(1, provider.rows.size)
        assertEquals(65_000, requireNotNull(provider.rows.values.single().getAsInteger("last_playback_position_millis")).toInt())
    }

    @Test fun failedNativeInsertDoesNotThrottleTheNextRetry() = runBlocking<Unit> {
        provider.rejectNext = true
        send(LibraryStore.historyFor(42)!!); assertTrue(provider.rows.isEmpty())
        send(LibraryStore.historyFor(42)!!); assertEquals(1, provider.rows.size)
    }

    @Test fun profileSwitchAdmissionWaitsForTheActualProviderEffectToFinish() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        provider.entered = entered; provider.release = release
        val effect = async(Dispatchers.IO) { send(LibraryStore.historyFor(42)!!) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val switch = async(start = CoroutineStart.UNDISPATCHED) { Profiles.withActiveProfile("default") { true } }
            assertFalse(switch.isCompleted)
            release.countDown(); withTimeout(5000) { effect.await(); assertTrue(switch.await()) }
        } finally { release.countDown(); effect.cancelAndJoin() }
    }
}
