package com.anilili.data.library

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CustomListRuntimeIntegrationTest {
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private var profile = "profile"
    private val name = "custom-list-runtime.db"
    private val source get() = LegacyMediaSnapshot(mapOf("custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", emptyList(), 5)))))
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("custom-list-recovery", Context.MODE_PRIVATE)
    private val client = OkHttpClient()
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        AuthManager.init(context); MalAuthManager.init(context, client)
        assertTrue(prefs.edit().clear().putString("custom_lists", "original recovery text").putString("custom_list_ops", "original operations").commit())
        runtime = LegacyLibraryRuntime(database, { profile }, CustomListStore::acceptCommitted)
        CustomListStore.init(prefs, runtime)
    }
    @After fun close() {
        CustomListStore.init(prefs)
        database.close(); context.deleteDatabase(name)
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
    }
    private suspend fun stored() = database.transaction("profile") { legacyLibraryState() }

    @Test fun actualCreateAndFileAwaitOneCommitAndNeverModifyTheRecoveryPreferences() = runBlocking<Unit> {
        val before = prefs.all.toMap()
        val result = async(start = CoroutineStart.UNDISPATCHED) { CustomListStore.create("New", WatchlistEntry(42, "Title", null)) }
        assertFalse(result.isCompleted); assertTrue(CustomListStore.lists.value.isEmpty())
        runtime.initialize(source)
        assertEquals("New", result.await())
        val list = CustomListStore.list("New")!!
        assertEquals(listOf(42), list.entries.map { it.anilistId })
        assertEquals(stored().customLists, CustomListStore.lists.value)
        assertEquals(CustomListOps(creates = listOf("New"), adds = mapOf("new" to listOf(42))), stored().customListOps)
        assertEquals(before, prefs.all)
        database.close(); database = MediaDatabase(context, name)
        assertEquals(listOf(42), stored().customLists.first { it.name == "New" }.entries.map { it.anilistId })
    }

    @Test fun invalidInitialMemberLeavesNoEmptyListIntentOrPublishedSuccess() = runBlocking<Unit> {
        runtime.initialize(source)
        val before = stored(); val shown = CustomListStore.lists.value; val revision = database.changes.value
        try { CustomListStore.create("Must roll back", WatchlistEntry(0, "Invalid", null)); fail("Invalid member left a partial list") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(shown, CustomListStore.lists.value); assertEquals(revision, database.changes.value)
        assertNull(CustomListStore.list("Must roll back"))
    }

    @Test fun publicRenameDeleteAndSourcesEditsUseTheSameCommittedListsAndIntentQueue() = runBlocking<Unit> {
        runtime.initialize(source)
        val observer = launch(Dispatchers.Default) { runtime.observeChanges() }
        try {
            val account = database.accountScope("profile")
            CustomListStore.create("New", WatchlistEntry(42, "Title", null))
            val sourceLists = SourceListStore(database)
            val id = sourceLists.page(account).single { it.name == "New" }.id
            assertEquals("Renamed", CustomListStore.rename("New", "Renamed"))
            assertEquals(id, sourceLists.page(account).single { it.name == "Renamed" }.id)
            sourceLists.setMember(account, id, legacyAndroidAnimeRef(42), false, false)
            withTimeout(5000) { CustomListStore.lists.first { lists -> lists.single { it.name == "Renamed" }.entries.isEmpty() } }
            assertEquals(stored().customLists, CustomListStore.lists.value)
            assertEquals(listOf(42), stored().customListOps.removes["renamed"])
            CustomListStore.delete("Renamed")
            assertNull(CustomListStore.list("Renamed")); assertEquals(stored().customLists, CustomListStore.lists.value)
            assertTrue(stored().customListOps.deletes.contains("Renamed"))
        } finally { observer.cancelAndJoin() }
    }

    @Test fun compatibilityWriterDoesNotPublishWhenItsPairedPreferenceCommitFails() = runBlocking<Unit> {
        val actual = prefs
        val failing = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        CustomListStore.init(failing)
        val before = actual.all.toMap(); val shown = CustomListStore.lists.value
        try { CustomListStore.create("No success", WatchlistEntry(42, "Title", null)); fail("Failed commit reported creation") }
        catch (_: IOException) { }
        assertEquals(before, actual.all); assertEquals(shown, CustomListStore.lists.value)
    }

    @Test fun delayedDialogSaveKeepsItsOriginatingTicketInsteadOfWritingToTheNextProfile() = runBlocking<Unit> {
        runtime.initialize(source)
        val ticket = CustomListStore.captureWriteTicket()
        val before = stored(); val shown = CustomListStore.lists.value
        profile = "other"
        try { CustomListStore.create("Late dialog", ticket = ticket); fail("Delayed dialog wrote after switching profile") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"
        assertEquals(before, stored()); assertEquals(shown, CustomListStore.lists.value)
    }
}
