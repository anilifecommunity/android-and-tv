package com.anilili.data.library

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.reading.ReadingProgressStore
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceLibraryStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: SourceLibraryStore
    private val source = InstalledExtensionSource("a".repeat(64), "https://repository.example/", "quickjs:fixture",
        "Fixture", "1", 1, "b".repeat(64), 1, true, null)
    private fun item(kind: MediaKind = MediaKind.TV, adult: Boolean? = false, id: String = "42", title: String = "Fixture title", format: String? = null): SourceMediaItem {
        val bound = MediaSourceRef("quickjs", "origin-${extensionSha256(source.baseUrl.toByteArray())}", "fixture",
            extensionSha256(id.toByteArray()), IdentityProvenance("fixture"))
        val ref = MediaRef(kind, bound.mediaKey(kind), emptyList(), format = format, sourceRef = bound)
        return SourceMediaItem("profile", "c".repeat(64), ref, "https://provider.example/title/42?token=private-fixture",
            title, null, null, null, emptyList(), null, adult, null, null, null, null, null, emptyList())
    }
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath("source-library.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        IncognitoMode.init(context); IncognitoMode.set(false)
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); context.deleteDatabase("source-library.db") }
    private fun unit(item: SourceMediaItem, id: String = "unit-12.5") = SourceMediaUnit(item.profileId, item.configurationSha256,
        item.ref, id, "https://provider.example/chapter/private", "Chapter 12.5", "12.5", null, null, null, null, null, null, null)
    private fun metadata(item: SourceMediaItem, saved: Boolean = true, history: Boolean = false, status: String = "CURRENT") =
        LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(item.ref)); put("title", item.title)
            put("isAdult", item.isAdult?.let(::JsonPrimitive) ?: JsonNull); put("status", status)
            if (saved) put("savedAt", 1L)
            if (history) put("watchedAt", 1L)
        })
    private fun membership(parent: String, ref: MediaRef, position: Int = 0) = LocalEntity(LocalCollection.LIST_MEMBER, buildJsonObject {
        put("parentId", parent); put("ref", storageJson.encodeToJsonElement(ref)); put("position", position); put("addedAt", 1L)
    })
    private suspend fun counts(account: AccountScope, filter: SourceLibraryFilter = SourceLibraryFilter()) =
        store.counts(account, filter, database.libraryChanges.value)

    @Test fun savedSourceBindingsAndReopenedTitlesRetainTheirReadingClassification() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        for (format in listOf("MANHWA", "WEBTOON")) {
            val title = item(MediaKind.MANGA, id = format, format = format)
            store.save(account, source, title, "PLANNING")
            assertEquals(format, store.get(account, title.ref)?.ref?.format)
            assertEquals(format, store.open(account, title.ref)?.item?.ref?.format)
            assertEquals(title.ref.target, store.open(account, title.ref)?.item?.ref?.target)
        }
        assertEquals(setOf("MANHWA", "WEBTOON"), store.page(account, MediaKind.MANGA).entries.map { it.ref.format }.toSet())
    }

    @Test fun contextualPagingAndCountsShareTypedClassificationWithoutExposingGlobalTotals() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val lists = SourceListStore(database)
        val mixed = lists.create(account, "Mixed")
        val scoped = lists.create(account, "Reading", kinds = sourceListKindsFor(MediaKind.MANGA))
        val titles = listOf(item(MediaKind.MANGA, id = "unknown"), item(MediaKind.MANGA, id = "manhwa", format = "MANHWA"),
            item(MediaKind.MANGA, id = "webtoon", format = "WEBTOON"), item(MediaKind.COMIC, id = "comic"),
            item(MediaKind.MOVIE, id = "film"), item(MediaKind.TV, id = "series"), item(MediaKind.NOVEL, id = "novel"),
            item(MediaKind.MANGA, adult = true, id = "adult", format = "MANHWA"))
        database.transaction("profile") { titles.forEach { put(metadata(it)); put(membership(mixed.id, it.ref)) } }
        val manhwa = ContentSelection(ContentMode.COMICS, comicFormat = com.anilili.data.settings.ComicFormat.MANHWA)
        for ((selection, expected) in listOf(manhwa to 1,
            ContentSelection(ContentMode.COMICS, comicFormat = com.anilili.data.settings.ComicFormat.WEBTOON) to 1,
            ContentSelection(ContentMode.COMICS) to 4, ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV) to 1)) {
            val filter = SourceLibraryFilter(selection = selection)
            val count = counts(account, filter)
            val page = store.page(account, selection = selection)
            assertEquals(expected, page.entries.size); assertTrue(page.entries.all { selection.matches(it.ref) })
            assertEquals(expected.toLong(), count.matching[mixed.id]); assertEquals(8L, count.totals[mixed.id])
        }
        val reading = counts(account, SourceLibraryFilter(selection = manhwa))
        val films = counts(account, SourceLibraryFilter(selection = ContentSelection(ContentMode.MOVIE_TV)))
        assertNotSame(reading, films)
        assertTrue(reading.shows(scoped, null)); assertFalse(films.shows(scoped, scoped.id))
        val unmatched = counts(account, SourceLibraryFilter(query = "missing", selection = manhwa))
        assertFalse(unmatched.shows(mixed, null)); assertTrue(unmatched.shows(mixed, mixed.id))
        val original = counts(account, SourceLibraryFilter(selection = manhwa))
        database.transaction("profile") { put(metadata(item(MediaKind.MANGA, id = "manhwa", format = "WEBTOON"))) }
        val corrected = counts(account, SourceLibraryFilter(selection = manhwa))
        assertNotSame(original, corrected); assertNull(corrected.matching[mixed.id]); assertEquals(8L, corrected.totals[mixed.id])
        assertTrue(store.page(account, selection = manhwa).entries.isEmpty())
        assertTrue(store.page(account).entries.any { it.ref.kind == MediaKind.NOVEL })
    }

    @Test fun regroupedModesDoNotRewriteSavedNovelsOrTheirExactResumePosition() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val novel = item(MediaKind.NOVEL, id = "saved-novel")
        val chapter = unit(novel, "chapter-12.5")
        store.save(account, source, novel, "CURRENT")
        val history = store.prepareHistory(account, source, novel, chapter, false)!!
        ReadingProgressStore(database).save("profile", novel.ref, chapter.unitId, 321, 1000, false, account = account, history = history)
        for (mode in ContentMode.entries) {
            assertTrue(store.page(account, selection = ContentSelection(mode)).entries.isEmpty())
            assertTrue(store.page(account, history = true, selection = ContentSelection(mode)).entries.isEmpty())
        }
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        val reopened = store.open(account, novel.ref)!!
        assertEquals(novel.ref, reopened.item.ref)
        assertEquals(chapter.unitId, reopened.unitId)
        assertEquals(321, ReadingProgressStore(database).get("profile", novel.ref, chapter.unitId)!!.position)
        assertEquals(novel.ref, store.page(account, history = true).entries.single().ref)
    }

    @Test fun countsScanAllPagesAndReuseImmutableResultsAcrossResizeAndSeparateKindFilters() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val lists = SourceListStore(database)
        val first = lists.create(account, "First"); val second = lists.create(account, "Second"); val empty = lists.create(account, "Empty")
        database.transaction("profile") {
            repeat(251) { index ->
                val title = item(MediaKind.MANGA, id = index.toString(), title = "Book$index")
                put(metadata(title)); put(membership(first.id, title.ref, index))
                if (index < 2) put(membership(second.id, title.ref, index))
            }
        }
        val filter = SourceLibraryFilter(MediaKind.MANGA)
        val original = counts(account, filter)
        assertEquals(251L, original.matching[first.id]); assertEquals(2L, original.matching[second.id])
        assertEquals(251L, original.totals[first.id]); assertTrue(original.shows(empty, null))
        assertEquals(100, store.page(account, MediaKind.MANGA).entries.size)
        store.page(account, MediaKind.MANGA, offset = 100, limit = 50)
        assertSame(original, counts(account, filter))
        val television = counts(account, SourceLibraryFilter(MediaKind.TV))
        assertFalse(television.shows(first, null)); assertTrue(television.shows(first, first.id)); assertTrue(television.shows(empty, null))
        assertSame(original, counts(account, filter))
        val query = counts(account, filter.copy(query = "Book1"))
        assertEquals(111L, query.matching[first.id]); assertEquals(1L, query.matching[second.id])
        assertEquals(251L, query.totals[first.id])
        try { (original.matching as MutableMap<String, Long>).clear(); fail("Caller poisoned cached counts") } catch (_: UnsupportedOperationException) { }
        assertEquals(251L, counts(account, filter).matching[first.id])
    }

    @Test fun countsApplyTheSameAgeKindStatusQueryAndSavedHistoryRulesAsTheSourceLibrary() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val lists = SourceListStore(database)
        val list = lists.create(account, "Mixed")
        val manga = item(MediaKind.MANGA, id = "same", title = "Safe reading")
        val movie = item(MediaKind.MOVIE, id = "same", title = "Safe film")
        val adult = item(MediaKind.TV, adult = true, id = "adult")
        val unknown = item(MediaKind.NOVEL, adult = null, id = "unknown")
        val history = item(MediaKind.MANGA, id = "history")
        val outside = item(MediaKind.MANGA, id = "outside")
        database.transaction("profile") {
            put(metadata(manga)); put(metadata(movie, status = "PAUSED")); put(metadata(adult)); put(metadata(unknown))
            put(metadata(history, saved = false, history = true)); put(metadata(outside, saved = false))
            listOf(manga, movie, adult, unknown, history, outside).forEach { put(membership(list.id, it.ref)) }
        }
        assertEquals(2L, counts(account).matching[list.id]); assertEquals(6L, counts(account).totals[list.id])
        assertEquals(4L, counts(account, SourceLibraryFilter(hideAdult = false)).matching[list.id])
        assertEquals(1L, counts(account, SourceLibraryFilter(MediaKind.MANGA, "safe", "CURRENT")).matching[list.id])
        assertEquals(1L, counts(account, SourceLibraryFilter(MediaKind.MOVIE, "safe", "PAUSED")).matching[list.id])
        assertEquals(1L, counts(account, SourceLibraryFilter(history = true)).matching[list.id])
        val scoped = lists.create(account, "Scoped", kinds = sourceListKindsFor(MediaKind.MANGA))
        assertTrue(counts(account, SourceLibraryFilter(MediaKind.MANGA)).shows(scoped, null))
        assertFalse(counts(account, SourceLibraryFilter(MediaKind.MOVIE)).shows(scoped, scoped.id))
        assertTrue(counts(account).shows(scoped, null))
    }

    @Test fun progressReceiptsAndTimestampsDoNotRecountButInputChangesAndDeletionInvalidate() = runBlocking<Unit> {
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val account = database.accountScope("profile"); val title = item(MediaKind.MANGA)
        val row = metadata(title, history = true)
        database.transaction("profile") { put(row) }
        val lists = SourceListStore(database); val list = lists.create(account, "List", title.ref)
        val original = counts(account)
        ReadingProgressStore(database).save("profile", title.ref, "unit", 1, 10, false, account = account)
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, JsonObject(row.value + buildJsonObject { put("watchedAt", 99L); put("updatedAt", 99L); put("currentUnitId", "other") })))
            claimOutbox().forEach { assertTrue(acknowledge(it.opId, 1L)) }; setCursor("cursor_0123456789")
        }
        assertSame(original, counts(account))
        val before = database.libraryChanges.value
        database.transaction("profile") { put(LocalEntity(LocalCollection.LIBRARY, JsonObject(row.value + ("isAdult" to JsonPrimitive(true))))) }
        assertTrue(database.libraryChanges.value > before)
        try { store.counts(account, SourceLibraryFilter(), before); fail("Stale count request succeeded") } catch (_: StaleLibraryCounts) { }
        val changed = counts(account)
        assertNotSame(original, changed); assertNull(changed.matching[list.id]); assertEquals(1L, changed.totals[list.id])
        lists.delete(account, list.id)
        assertTrue(counts(account).totals.isEmpty()); assertTrue(counts(account).matching.isEmpty())
    }

    @Test fun failedTransactionsDoNotPublishCountRevisionsOrInvalidateTheGoodSnapshot() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val title = item(MediaKind.MANGA)
        val row = metadata(title)
        database.transaction("profile") { put(row) }
        val lists = SourceListStore(database); val list = lists.create(account, "List", title.ref)
        val original = counts(account); val revision = database.libraryChanges.value
        try {
            database.transaction("profile") {
                put(LocalEntity(LocalCollection.LIBRARY, JsonObject(row.value + ("title" to JsonPrimitive("Failed edit")))))
                error("fixture")
            }
        } catch (_: IllegalStateException) { }
        assertEquals(revision, database.libraryChanges.value); assertSame(original, counts(account))
        assertEquals(1L, original.matching[list.id])
    }

    @Test fun countNamespacesRejectRetiredAccountsAndNeverReuseAnotherProfileOrBinding() = runBlocking<Unit> {
        val guest = database.accountScope("profile"); val title = item(MediaKind.MANGA)
        database.transaction("profile") { put(metadata(title)) }
        val lists = SourceListStore(database); val list = lists.create(guest, "Guest", title.ref)
        val original = counts(guest)
        val parent = database.transaction("profile") { entity(LocalCollection.LIST, list.id)!! }
        database.transaction("other-profile") { put(parent) }
        val other = counts(database.accountScope("other-profile"))
        assertTrue(other.matching.isEmpty()); assertTrue(other.totals.isEmpty())
        assertNotSame(original, counts(guest))
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding); put(parent) }
        try { counts(guest); fail("Retired guest read cached counts") } catch (_: StaleAccountScopeException) { }
        assertTrue(counts(database.accountScope("profile")).matching.isEmpty())
        database.transaction("profile") { signOut(binding) }
        assertEquals(1L, counts(guest).matching[list.id])
    }

    @Test fun countRowsUseStableKeysetOrderAndIndexedQueriesWithoutTimestampOffsets() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val lists = SourceListStore(database)
        val list = lists.create(account, "List")
        val titles = (0..6).map { item(MediaKind.MANGA, id = "$it") }
        database.transaction("profile") {
            titles.reversed().forEachIndexed { index, title ->
                put(metadata(title)); put(membership(list.id, title.ref, index))
            }
            val first = libraryCountRows(null, 3)
            val next = libraryCountRows(first.last().key, 3)
            val last = libraryCountRows(next.last().key, 3)
            val expected = titles.map { "${it.ref.kind}:${it.ref.mediaKey}" }.sorted()
            assertEquals(expected, (first + next + last).map { it.key })
            val members = listCountMembershipRows(null, 3)
            val remaining = listCountMembershipRows(members.last().key, 10)
            assertEquals(expected.map { "${list.id}:$it" }, (members + remaining).map { it.key })
            assertTrue(listCountMembershipRows(remaining.last().key).isEmpty())
        }
        for (table in listOf("library_items", "list_memberships")) {
            database.readableDatabase.rawQuery("EXPLAIN QUERY PLAN SELECT entity_key FROM $table WHERE profile_id=? AND scope=? AND entity_key>? ORDER BY entity_key LIMIT 100",
                arrayOf("profile", "guest", "key")).use { rows ->
                val details = buildList { while (rows.moveToNext()) add(rows.getString(3)) }.joinToString(" ")
                assertTrue(details, details.uppercase().contains("SEARCH"))
                assertFalse(details, details.uppercase().contains("TEMP B-TREE"))
            }
        }
    }

    @Test fun cacheEvictsOldFiltersAndSavedHistoryPresenceChangesInvalidate() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val title = item(MediaKind.MANGA)
        val row = metadata(title)
        database.transaction("profile") { put(row) }
        SourceListStore(database).create(account, "List", title.ref)
        val original = counts(account)
        repeat(4) { counts(account, SourceLibraryFilter(query = "query$it")) }
        assertNotSame(original, counts(account))
        val saved = counts(account)
        database.transaction("profile") { put(metadata(title, saved = false, history = true)) }
        assertNotSame(saved, counts(account)); assertTrue(counts(account).matching.isEmpty())
        assertEquals(1L, counts(account, SourceLibraryFilter(history = true)).matching.values.single())
    }

    @Test fun realProgressAddsExactSourceHistoryAcrossKindsWithoutCreatingBookmarks() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        for (kind in MediaKind.entries) {
            val title = item(kind); val unit = unit(title)
            val history = store.prepareHistory(account, source, title, unit, false)!!
            assertNull(store.get(account, title.ref))
            if (kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV)) {
                VideoProgressStore(database).save(account, title.ref, unit.unitId, 0, 10_000, false, history = history)
                assertNull(store.get(account, title.ref))
                VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 10_000, false, history = history)
            } else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
            assertTrue(store.page(account, kind).entries.isEmpty())
            val row = store.page(account, kind, history = true).entries.single()
            assertFalse(row.saved); assertEquals(unit.unitId, row.unitId); assertNotNull(row.watchedAt)
            assertEquals(unit.unitId, store.open(account, title.ref)!!.unitId)
            store.save(account, source, title, "PAUSED"); store.remove(account, title.ref)
            assertEquals(unit.unitId, store.page(account, kind, history = true).entries.single().unitId)
        }
        database.transaction("profile") {
            assertEquals(6, entities(LocalCollection.SOURCE_BINDING).size)
            assertTrue(outbox().all { it.collection in setOf(LocalCollection.LIBRARY, LocalCollection.PROGRESS) })
            assertTrue(outbox().none { it.value.toString().contains("provider.example") || it.value.toString().contains("private-fixture") })
        }
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        assertEquals(6, store.page(account, history = true).entries.size)
        assertEquals("unit-12.5", store.open(account, item().ref)!!.unitId)
    }

    @Test fun historyFailureRollsBackReadingAndVideoPositionsBindingAndOutbox() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        database.writableDatabase.execSQL("CREATE TRIGGER reject_history BEFORE INSERT ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        for (kind in listOf(MediaKind.TV, MediaKind.MANGA, MediaKind.NOVEL)) {
            val title = item(kind); val unit = unit(title)
            val history = store.prepareHistory(account, source, title, unit, false)!!
            try {
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, false, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
                fail("Failed history committed a partial position")
            } catch (_: android.database.sqlite.SQLiteException) { }
            database.transaction("profile") {
                for (collection in listOf(LocalCollection.LIBRARY, LocalCollection.SOURCE_BINDING, LocalCollection.PROGRESS, LocalCollection.READING_POSITION))
                    assertTrue(entities(collection).isEmpty())
                assertTrue(outbox().isEmpty())
            }
        }
    }

    @Test fun automaticHistoryHonoursCapturedAndCurrentPrivacyAndExactUnitAndAccount() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        for (kind in listOf(MediaKind.TV, MediaKind.MANGA, MediaKind.NOVEL)) {
            val title = item(kind); val unit = unit(title)
            assertNull(store.prepareHistory(account, source, title, unit, true))
            val history = store.prepareHistory(account, source, title, unit, false)!!
            for (captured in listOf(false, true)) {
                IncognitoMode.set(!captured)
                assertNull(store.prepareHistory(account, source, title, unit, true))
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, captured, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, captured, account = account, history = history)
            }
            IncognitoMode.set(false)
            try {
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, "another-unit", 1234, 9999, false, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, "another-unit", 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
                fail("History reassigned to another unit")
            } catch (_: IllegalArgumentException) { }
        }
        database.transaction("profile") {
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(entities(LocalCollection.PROGRESS).isEmpty())
            assertTrue(entities(LocalCollection.READING_POSITION).isEmpty()); assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
        }
        val title = item(); val unit = unit(title)
        val old = store.prepareHistory(account, source, title, unit, false)!!
        database.transaction("profile") { activateBinding(CloudBinding("new-account", "remote")) }
        try { VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, false, history = old); fail("Stale account wrote history") }
        catch (_: StaleAccountScopeException) { }
        try { VideoProgressStore(database).save(database.accountScope("profile"), title.ref, unit.unitId, 1234, 9999, false, history = old); fail("History moved to a new account") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun offlineHistoryKeepsAnExistingParentBindingAndRollsBackWithItsPosition() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val title = item(MediaKind.MANGA); val unit = unit(title)
        store.save(account, source, title, "PAUSED")
        val binding = database.transaction("profile") { entities(LocalCollection.SOURCE_BINDING).single() }
        val record = ReadingDownload("d".repeat(64), title.ref, unit.unitId, source.ownerKey, title.title, unit.title,
            ReadingDownloadStatus.DONE, "e".repeat(32), 1L, pageCount = 2, pagesDone = 2, bytes = 42, artifactSha256 = "f".repeat(64), isAdult = false)
        val history = SourceHistoryWrite.offline(account, record, false)!!
        val progress = ReadingProgressStore(database)
        database.writableDatabase.execSQL("CREATE TRIGGER reject_offline_history BEFORE UPDATE ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { progress.save("profile", title.ref, unit.unitId, 1, 2, false, account = account, history = history); fail("Partial offline history") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertNull(progress.get("profile", title.ref, unit.unitId))
        assertNull(store.get(account, title.ref)!!.watchedAt)
        database.writableDatabase.execSQL("DROP TRIGGER reject_offline_history")
        progress.save("profile", title.ref, unit.unitId, 1, 2, false, account = account, history = history)
        assertEquals("PAUSED", store.get(account, title.ref)!!.status)
        assertTrue(store.get(account, title.ref)!!.saved)
        assertEquals(title.locator, store.open(account, title.ref)!!.item.locator)
        database.transaction("profile") { assertEquals(binding, entities(LocalCollection.SOURCE_BINDING).single()) }
    }

    @Test fun metadataSyncAndPrivateSourceBindingStaySeparateAcrossKindsAndRestart() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        for (kind in MediaKind.entries) store.save(account, source, item(kind), "PLANNING")
        database.transaction("profile") {
            assertEquals(6, entities(LocalCollection.LIBRARY).size)
            assertEquals(6, entities(LocalCollection.SOURCE_BINDING).size)
            assertTrue(entities(LocalCollection.SOURCE_BINDING).all { !it.value.toString().contains("private-fixture") })
            assertEquals(6, outbox().size)
            assertTrue(outbox().all { it.collection == LocalCollection.LIBRARY && !it.value.toString().contains("provider.example") })
        }
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        val saved = store.open(account, item().ref)!!
        assertEquals(source.ownerKey, saved.ownerKey)
        assertEquals(item().locator, saved.item.locator)
        assertEquals("c".repeat(64), saved.item.configurationSha256)
        assertEquals(1, store.page(account, MediaKind.TV).entries.size)
        for ((offset, limit) in listOf(-1 to 1, 0 to 0, 0 to 1001)) {
            try { store.page(account, offset = offset, limit = limit); fail("Unbounded page accepted") } catch (_: IllegalArgumentException) { }
        }
        assertNull(store.get(database.accountScope("other-profile"), item().ref))
        database.transaction("profile") { activateBinding(CloudBinding("other-account", "remote"), replaceExisting = true) }
        assertNull(store.open(database.accountScope("profile"), item().ref))
        try { store.open(account, item().ref); fail("Stale account accepted") } catch (_: StaleAccountScopeException) { }
    }

    @Test fun listPagingKeepsTypedFiltersUnbookmarkedMembersAndTheirOriginalSourceWithoutCreatingHistory() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = item(id = "first", title = "First")
        val adult = item(id = "adult", adult = true); val unknown = item(id = "unknown", adult = null)
        val reading = item(MediaKind.MANGA, id = "reading", title = "Second")
        listOf(first, adult, unknown, reading).forEach { store.save(account, source, it, "PAUSED") }
        val lists = SourceListStore(database)
        val list = lists.create(account, "List", first.ref)
        listOf(adult, unknown, reading).forEach { lists.setMember(account, list.id, it.ref, true) }
        val other = lists.create(account, "Other", reading.ref)
        ReadingProgressStore(database).save("profile", reading.ref, "unit", 2, 10, false, account = account)
        store.remove(account, first.ref)
        val page = store.page(account, limit = 1, listId = list.id)
        assertEquals(first.ref, page.entries.single().ref)
        assertFalse(page.entries.single().saved); assertNull(page.entries.single().watchedAt)
        assertEquals(reading.ref, store.page(account, offset = page.nextOffset!!, limit = 1, listId = list.id).entries.single().ref)
        assertEquals(listOf(reading.ref), store.page(account, MediaKind.MANGA, listId = list.id, query = "second", status = "PAUSED").entries.map { it.ref })
        assertEquals(4, store.page(account, listId = list.id, hideAdult = false).entries.size)
        val group = SourceGroupStore(database).create(account, "Group", first.ref)
        try { store.page(account, listId = list.id, groupId = group.id); fail("Ambiguous parent accepted") } catch (_: IllegalArgumentException) { }
        try { store.page(database.accountScope("other-profile"), listId = list.id); fail("Other profile read a list") } catch (_: IllegalStateException) { }
        lists.delete(account, list.id)
        assertNotNull(store.open(account, first.ref)); assertEquals(listOf(reading.ref), lists.members(account, other.id))
        assertEquals(2, ReadingProgressStore(database).get("profile", reading.ref, "unit")!!.position)
        try { store.page(account, listId = list.id); fail("Deleted list remained available") } catch (_: IllegalStateException) { }
    }

    @Test fun failedMetadataCommitRollsBackTheBindingAndOutboxTogether() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        database.writableDatabase.execSQL("CREATE TRIGGER reject_library BEFORE INSERT ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { store.save(account, source, item(), "CURRENT"); fail("Rejected metadata committed") } catch (_: android.database.sqlite.SQLiteException) { }
        database.transaction("profile") {
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty())
            assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            assertTrue(outbox().isEmpty())
        }
    }

    @Test fun explicitPrivateEditsAgeFiltersAndBookmarkRemovalPreserveIndependentProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        IncognitoMode.set(true)
        store.save(account, source, item(), "CURRENT")
        assertEquals("CURRENT", store.page(account).entries.single().status)
        store.remove(account, item().ref)
        IncognitoMode.set(false)
        assertTrue(store.page(account).entries.isEmpty())
        store.save(account, source, item(adult = null), "CURRENT")
        assertTrue(store.page(account).entries.isEmpty())
        assertEquals(1, store.page(account, hideAdult = false).entries.size)
        store.save(account, source, item(), "PAUSED")
        VideoProgressStore(database).save(account, item().ref, "unit", 1234, 9999, false)
        store.remove(account, item().ref)
        assertTrue(store.page(account).entries.isEmpty())
        assertFalse(store.get(account, item().ref)!!.saved)
        assertEquals(1234L, VideoProgressStore(database).get(account, item().ref, "unit")!!.positionMs)
        assertEquals(source.ownerKey, store.open(account, item().ref)!!.ownerKey)
        try { store.save(account, source.copy(baseUrl = "https://other.example/"), item(), "CURRENT"); fail("Source transferred") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun schemaSixUpgradeAddsOnlyBindingsAndRetainsLibraryProgressAndOutbox() = runBlocking<Unit> {
        val ref = item().ref
        val row = LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(ref)); put("title", "Existing") })
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); put(row) }
        val account = database.accountScope("profile")
        VideoProgressStore(database).save(account, ref, "unit", 1234, 9999, false)
        database.writableDatabase.execSQL("DROP TABLE source_bindings")
        database.writableDatabase.execSQL("DROP TABLE anime_local")
        database.writableDatabase.execSQL("DROP TABLE tracker_work_review")
        database.writableDatabase.version = 6
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(1234L, VideoProgressStore(database).get(account, ref, "unit")!!.positionMs)
        database.transaction("profile") {
            assertEquals(row, entity(LocalCollection.LIBRARY, row.key))
            assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            assertEquals(2, outbox().size)
        }
        store.save(account, source, item(), "CURRENT")
        assertEquals(source.ownerKey, store.open(account, ref)!!.ownerKey)
    }

    @Test fun anEncryptedBindingCannotBeReusedByAnotherAccountOrExportedAsAnOperation() = runBlocking<Unit> {
        val first = CloudBinding("account-one", "remote")
        database.transaction("profile") { activateBinding(first) }
        store.save(database.accountScope("profile"), source, item(), "CURRENT")
        val rows = database.transaction("profile") { entities(LocalCollection.LIBRARY).single() to entities(LocalCollection.SOURCE_BINDING).single() }
        try { rows.second.portableValue(); fail("Private binding exported") } catch (_: IllegalArgumentException) { }
        database.transaction("profile") {
            activateBinding(CloudBinding("account-two", "remote"), replaceExisting = true)
            put(rows.first); put(rows.second)
        }
        try { store.open(database.accountScope("profile"), item().ref); fail("Wrong AAD accepted") }
        catch (_: java.security.GeneralSecurityException) { }
        try {
            LocalEntity(LocalCollection.SOURCE_BINDING, buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(item().ref)); put("payload", item().locator)
            })
            fail("Plain source URL stored")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun titleAndStatusSearchFindOlderRowsBeyondTheDisplayedPage() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        repeat(20) { store.save(account, source, item(id = "$it", title = "Other $it"), "CURRENT") }
        val target = item(id = "old", title = "CAFÉ CODE")
        store.save(account, source, target, "PAUSED")
        database.writableDatabase.execSQL("UPDATE library_items SET updated_at=0 WHERE media_key=?", arrayOf(target.ref.mediaKey))
        assertEquals(target.ref, store.page(account, limit = 1, query = "café", status = "PAUSED").entries.single().ref)
        assertTrue(store.page(account, limit = 1, query = "café", status = "CURRENT").entries.isEmpty())
        try { store.page(account, query = "x".repeat(257)); fail("Unbounded search accepted") } catch (_: IllegalArgumentException) { }
        try { store.page(account, status = "unknown"); fail("Unknown status accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun emptySearchBatchesRetainAForwardCursorWithoutReadingTheWholeLibrary() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        database.transaction("profile") {
            repeat(1005) { index ->
                put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                    put("ref", storageJson.encodeToJsonElement(item(id = "$index").ref))
                    put("title", "Other"); put("savedAt", 1L); put("isAdult", false)
                }))
            }
        }
        val first = store.page(account, limit = 1, query = "missing")
        assertTrue(first.entries.isEmpty()); assertEquals(1000, first.nextOffset)
        val last = store.page(account, offset = first.nextOffset!!, limit = 1, query = "missing")
        assertTrue(last.entries.isEmpty()); assertNull(last.nextOffset)
    }

    @Test fun groupedPagesKeepManualOrderGlobalSearchAndActualMemberIndices() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = item(id = "first", title = "First")
        val hidden = item(adult = true, id = "hidden", title = "Hidden")
        val last = item(MediaKind.MANGA, id = "last", title = "CAFÉ target")
        for (title in listOf(first, hidden, last)) store.save(account, source, title, "CURRENT")
        val groups = SourceGroupStore(database)
        val group = groups.create(account, "Series")
        for (title in listOf(first, hidden, last)) groups.add(account, group.id, title.ref)
        val page = store.page(account, limit = 1, groupId = group.id)
        assertEquals(first.ref, page.entries.single().ref); assertEquals(0, page.entries.single().groupIndex)
        assertEquals(1, page.nextOffset)
        val next = store.page(account, offset = page.nextOffset!!, limit = 1, groupId = group.id)
        assertEquals(last.ref, next.entries.single().ref); assertEquals(2, next.entries.single().groupIndex)
        val found = store.page(account, kind = MediaKind.MANGA, limit = 1, query = "café", groupId = group.id)
        assertEquals(last.ref, found.entries.single().ref); assertEquals(2, found.entries.single().groupIndex)
        groups.moveMember(account, group.id, last.ref, 0)
        assertEquals(last.ref, store.page(account, limit = 1, groupId = group.id).entries.single().ref)
        store.remove(account, last.ref)
        assertEquals(last.ref, store.page(account, limit = 1, groupId = group.id).entries.single().ref)
        assertFalse(store.get(account, last.ref)!!.saved)
    }
}
