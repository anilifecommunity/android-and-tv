package com.anilili.ui.downloads

import android.app.Application
import android.net.Uri
import androidx.lifecycle.*
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.reading.*
import com.anilili.data.storage.*
import com.anilili.playback.PublishedFile
import com.anilili.ui.sources.stripShape
import com.anilili.ui.sources.SourceImageStrip
import com.anilili.ui.sources.SourceStripPage
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.jsonPrimitive
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBitmapFactory
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ReadingDownloadsViewModelTest {
    @Test fun offlineReadingAddsHistoryFromOwnedMetadataWithoutAParentNetworkLocator() {
        for (kind in listOf(MediaKind.MANGA, MediaKind.NOVEL)) {
            val record = saved(if (kind == MediaKind.MANGA) 1 else 2, kind = kind)
            waitFor { vm.state.value.rows.any { it.id == record.id } }
            vm.open(record); waitFor { !vm.state.value.busy && (vm.state.value.reader != null || vm.state.value.novel != null) }
            if (kind == MediaKind.MANGA) vm.position(vm.state.value.reader!!.unit, 0, 0.7)
            else vm.novelPosition(vm.state.value.novel!!.unit, 5, 700)
            vm.back(); waitFor { !vm.state.value.busy && vm.state.value.reader == null && vm.state.value.novel == null }
            runBlocking { database.transaction(account.profileId) {
                val history = entities(LocalCollection.LIBRARY, kind).single()
                assertEquals("Series", history.value.getValue("title").jsonPrimitive.content)
                assertEquals(record.unitId, history.value.getValue("currentUnitId").jsonPrimitive.content)
                assertNotNull(history.value["watchedAt"]); assertNull(history.value["savedAt"])
                assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            } }
        }
    }

    @Test fun aReaderOpenedPrivatelyStaysPrivateAfterTheSettingChanges() {
        val privacy = com.anilili.data.privacy.IncognitoMode
        privacy.init(context)
        try {
            for (kind in listOf(MediaKind.MANGA, MediaKind.NOVEL)) {
                val record = saved(if (kind == MediaKind.MANGA) 1 else 2, kind = kind)
                waitFor { vm.state.value.rows.any { it.id == record.id } }
                assertTrue(runBlocking { privacy.set(true) })
                vm.open(record); waitFor { !vm.state.value.busy && (vm.state.value.reader != null || vm.state.value.novel != null) }
                assertTrue(runBlocking { privacy.set(false) })
                if (kind == MediaKind.MANGA) vm.position(vm.state.value.reader!!.unit, 0, 0.7)
                else vm.novelPosition(vm.state.value.novel!!.unit, 5, 700)
                vm.back(); waitFor { !vm.state.value.busy && vm.state.value.reader == null && vm.state.value.novel == null }
                assertNull(runBlocking { progress.get(account.profileId, record.ref, record.unitId) })
                runBlocking { database.transaction(account.profileId) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()) } }
            }
        } finally { runBlocking { privacy.set(false) } }
    }
    @Test fun privateImageAndNovelMarksCannotBeFlushedAfterIncognitoIsDisabled() {
        val privacy = com.anilili.data.privacy.IncognitoMode
        privacy.init(context)
        try {
            for (kind in listOf(MediaKind.MANGA, MediaKind.NOVEL)) {
                val record = saved(if (kind == MediaKind.MANGA) 1 else 2, kind = kind)
                waitFor { vm.state.value.rows.any { it.id == record.id } }
                vm.open(record); waitFor { !vm.state.value.busy && (vm.state.value.reader != null || vm.state.value.novel != null) }
                assertTrue(runBlocking { privacy.set(true) })
                if (kind == MediaKind.MANGA) vm.position(vm.state.value.reader!!.unit, 0, 0.7)
                else vm.novelPosition(vm.state.value.novel!!.unit, 5, 700)
                assertTrue(runBlocking { privacy.set(false) })
                vm.back(); waitFor { !vm.state.value.busy && vm.state.value.reader == null && vm.state.value.novel == null }
                assertNull(runBlocking { progress.get(account.profileId, record.ref, record.unitId) })
            }
        } finally { runBlocking { privacy.set(false) } }
    }
    private fun append(strip: SourceImageStrip, count: Int) {
        strip.prepare(strip.snapshot.value.pages.last())
        waitFor { strip.snapshot.value.chapters.size == count && !strip.preparing.value }
    }
    private fun follow(strip: SourceImageStrip, page: SourceStripPage): Result<Boolean> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result = scope.async { runCatching { strip.follow(page, page) } }
            waitFor { result.isCompleted }
            return runBlocking { result.await() }
        } finally { scope.cancel() }
    }

    @Test fun adjacentSavedChaptersKeepTheirOwnProgressAndFlushBeforeAcceptingTheNextOwner() {
        val first = saved(1); val second = saved(2)
        waitFor { vm.state.value.rows.size == 2 }
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!; val strip = reader.strip!!
        append(strip, 2)
        assertSame(reader, vm.state.value.reader)
        val next = strip.snapshot.value.pages.last()
        vm.position(reader.unit, 0, 0.4)
        assertTrue(follow(strip, next).getOrThrow())
        assertSame(next.reader, strip.active.value)
        val old = runBlocking { progress.get(account.profileId, first.ref, first.unitId)!! }
        assertEquals(1, old.total); assertEquals(0.4, old.pageFraction!!, 0.0)
        assertFalse(runBlocking { progress.isRead(account.profileId, first.ref, first.unitId) })
        vm.position(next.reader.unit, next.page, 0.7); vm.back()
        waitFor { vm.state.value.reader == null && !vm.state.value.busy }
        assertEquals(0.7, runBlocking { progress.get(account.profileId, second.ref, second.unitId)!!.pageFraction!! }, 0.0)
        assertEquals(0.4, runBlocking { progress.get(account.profileId, first.ref, first.unitId)!!.pageFraction!! }, 0.0)
    }

    @Test fun failedBoundarySaveDoesNotAdvanceChapterAndExplicitRetryPreservesThePreviousMark() {
        val first = saved(1); val second = saved(2)
        waitFor { vm.state.value.rows.size == 2 }
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!; val strip = reader.strip!!
        append(strip, 2)
        val next = strip.snapshot.value.pages.last()
        database.writableDatabase.execSQL("CREATE TRIGGER reject_reader_position BEFORE INSERT ON reading_positions BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        vm.position(reader.unit, 0, 0.6)
        assertTrue(follow(strip, next).isFailure)
        waitFor { vm.state.value.saveFailed }
        assertSame(reader, strip.active.value)
        assertNull(runBlocking { progress.get(account.profileId, second.ref, second.unitId) })
        database.writableDatabase.execSQL("DROP TRIGGER reject_reader_position")
        vm.retrySave(); waitFor { !vm.state.value.saveFailed && !vm.state.value.busy }
        assertTrue(follow(strip, next).getOrThrow())
        assertEquals(0.6, runBlocking { progress.get(account.profileId, first.ref, first.unitId)!!.pageFraction!! }, 0.0)
    }

    @Test fun threeSavedChapterOwnersLeaveArchiveSlotsFreeAndDeletionOfAnyLoadedChapterRetiresThem() {
        val first = saved(1); val second = saved(2); saved(3)
        waitFor { vm.state.value.rows.size == 3 }
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val strip = vm.state.value.reader!!.strip!!
        append(strip, 2); append(strip, 3)
        val loaded = strip.snapshot.value.chapters
        runBlocking { withTimeout(5000) {
            files.open(account, first).use { files.open(account, second).use {
                for (chapter in loaded) assertEquals(1, chapter.stripShape(0, false).width)
            } }
        } }
        runBlocking { downloads.remove(account, second.id) }
        waitFor { vm.state.value.reader == null }
        for (chapter in loaded) {
            try { runBlocking { chapter.loadPage(0).close() }; fail("Deleted chapter window retained resources") } catch (_: IOException) { }
        }
    }

    @Test fun evictedOfflineOwnerClosesWithoutRetiringSurvivingChaptersOrTheirOriginalKeys() {
        val first = saved(1); saved(2); saved(3); saved(4)
        waitFor { vm.state.value.rows.size == 4 }
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val rootReader = vm.state.value.reader!!; val strip = rootReader.strip!!
        append(strip, 2); append(strip, 3)
        val before = strip.snapshot.value
        strip.visible(before.pages[1]); assertTrue(follow(strip, before.pages[1]).getOrThrow())
        strip.prepare(before.pages.last())
        waitFor { strip.snapshot.value.chapters.last().unit.unitId.startsWith("unit-4-") && !strip.preparing.value }
        assertEquals(before.pages.drop(1).map { it.key }, strip.snapshot.value.pages.take(2).map { it.key })
        try { runBlocking { rootReader.loadPage(0).close() }; fail("Evicted chapter retained its source") } catch (_: IOException) { }
        runBlocking { downloads.remove(account, first.id) }
        waitFor { vm.state.value.rows.size == 3 && !vm.state.value.loading }
        assertSame(rootReader, vm.state.value.reader)
        runBlocking { strip.snapshot.value.chapters.first().loadPage(0).use { assertArrayEquals(png, it.file.readBytes()) } }
        profile.value = "other"
        waitFor { vm.state.value.reader == null }
        assertFalse(strip.contains(strip.snapshot.value.chapters.first()))
    }

    @Test fun verifiedPageGeometryDoesNotNeedAThirdArchiveHandleOrAResourceCopy() {
        val record = saved(1)
        waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!
        assertNotNull(reader.chapterSource); assertNull(reader.archive)
        runBlocking { kotlinx.coroutines.withTimeout(5000) {
            files.open(account, record).use { files.open(account, record).use {
                val shape = reader.stripShape(0, false)
                assertEquals(1, shape.width); assertEquals(1, shape.height)
            } }
        } }
        assertTrue(File(context.cacheDir, "source-page-staging").listFiles().orEmpty().isEmpty())
    }
    @Test fun continuousGeometryProbesUseOnlyTheOwnedArchiveAndRetireWithTheirProfile() {
        val record = saved(1)
        waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!
        for (crop in listOf(false, true)) {
            val shape = runBlocking { reader.stripShape(0, crop) }
            assertEquals(1, shape.width); assertEquals(1, shape.height)
            assertEquals(SourceContentRect(0, 0, 1, 1), shape.content)
        }
        assertTrue(File(context.cacheDir, "source-page-staging").listFiles().orEmpty().isEmpty())
        profile.value = "other"
        waitFor { vm.state.value.reader == null && !vm.state.value.loading }
        try { runBlocking { reader.stripShape(0, false) }; fail("Retired strip probed a private archive") }
        catch (_: IllegalStateException) { }
    }
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var downloads: ReadingDownloadStore
    private lateinit var progress: ReadingProgressStore
    private lateinit var files: ReadingChapterFiles
    private lateinit var images: SourceImageRepository
    private lateinit var vm: ReadingDownloadsViewModel
    private val viewModels = ViewModelStore()
    private val progressInventory = ReadingProgressWriters()
    private val profile = MutableStateFlow<String?>("profile")
    private val hide = MutableStateFlow(false)
    private val account = AccountScope("profile", null)
    private var exportedChapters = emptyList<ReadingDownload>()
    private var exportedNumbers = true
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
    private fun root() = File(context.filesDir, "reading-chapters")
    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Reader did not reach the expected state: busy=${vm.state.value.busy}, loading=${vm.state.value.loading}, novel=${vm.state.value.novel != null}, message=${vm.state.value.message}", condition())
    }
    private fun saved(index: Int, group: String = "Group", number: String = "$index", kind: MediaKind = MediaKind.MANGA, body: String = "Novel text",
        styles: List<NovelInlineStyle> = emptyList(), illustrations: List<NovelIllustration> = emptyList()): ReadingDownload = runBlocking {
        val source = MediaSourceRef("quickjs", "repository", "source", "title", IdentityProvenance("fixture"))
        val ref = MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
        val unit = SourceMediaUnit("profile", "a".repeat(64), ref, "unit-$index-$group", "https://source.example/$index", "Chapter $number", number,
            null, group, null, null, null, null, null)
        val record = ReadingDownload(readingDownloadId("b".repeat(64), unit), ref, unit.unitId, "b".repeat(64), "Series", unit.title,
            ReadingDownloadStatus.DOWNLOADING, index.toString(16).padStart(32, '0'), index.toLong(), sourceOrdinal = number,
            groupId = readingDownloadGroupId("b".repeat(64), unit))
        val done = if (kind == MediaKind.NOVEL) {
            val pages = illustrations.mapNotNull { it.pageId }.mapIndexed { page, id ->
                images.stage(validate = {}) { it.write(png) }.use { files.savePage(account, record, page, id, it) }
            }
            files.publish(account, record, pages, files.saveText(account, record, body, styles, illustrations))
        } else {
            val page = images.stage(validate = {}) { it.write(png) }.use { files.savePage(account, record, 0, "image-sha256-" + index.toString(16).padStart(64, '0'), it) }
            files.publish(account, record, listOf(page))
        }
        done.also { downloads.putMany(account, listOf(it)) }
    }
    @Before fun start() {
        com.anilili.data.privacy.IncognitoMode.init(context)
        runBlocking { com.anilili.data.privacy.IncognitoMode.set(false) }
        context.deleteDatabase("offline-reader.db"); root().deleteRecursively()
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        database = MediaDatabase(context, "offline-reader.db"); downloads = ReadingDownloadStore(database); progress = ReadingProgressStore(database)
        images = SourceImageRepository(context, true, {}, broker = { error("Offline reads must not use HTTP") })
        files = ReadingChapterFiles(context, images) { owner ->
            check(owner.profileId == profile.value)
            database.transaction(owner.profileId) { requireAccountScope(owner) }
        }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ReadingDownloadsViewModel(database, files, downloads, progress, profile, hide, ready = {}, exporter = { owner, rows, numbers, progress ->
                    assertEquals(account, owner); exportedChapters = rows; exportedNumbers = numbers
                    progress(rows.size, rows.size)
                    PublishedFile(Uri.parse("content://fixture/book"), "Book.epub")
                }, progressInventory = progressInventory) as T
        }
        vm = ViewModelProvider(viewModels, factory)[ReadingDownloadsViewModel::class.java]
        vm.show(); waitFor { !vm.state.value.loading }
    }
    @After fun stop() {
        vm.stop(); viewModels.clear(); ShadowLooper.idleMainLooper()
        waitFor { !progressInventory.hasRetained }
        runBlocking { database.transaction("cleanup") { } }
        database.close(); root().deleteRecursively()
    }

    @Test fun offlinePagesUseOriginalIdentityAndRestoreProgressWithoutAnySourceInvocation() {
        val first = saved(1, number = "1.5"); saved(2, number = "2.1"); saved(3, group = "Other", number = "1.5")
        waitFor { vm.state.value.rows.size == 3 }
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!
        assertTrue(reader.pages.isEmpty()); assertEquals("", reader.unit.locator)
        assertEquals(listOf("1.5", "2.1"), reader.chapters.map { it.ordinal })
        runBlocking { reader.loadPage(0).use { assertArrayEquals(png, it.file.readBytes()); assertEquals(1, it.width) } }
        vm.position(reader.unit, 0, 0.4); vm.back()
        waitFor { vm.state.value.reader == null && !vm.state.value.busy }
        assertEquals(0.4, runBlocking { progress.get(account.profileId, first.ref, first.unitId)!!.pageFraction!! }, 0.00001)
        vm.open(first); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        assertEquals(0.4, vm.state.value.reader!!.fraction, 0.00001)
    }

    @Test fun clearingTheActualViewModelWhileStorageIsHeldStillCommitsItsAcceptedFinalPage() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = requireNotNull(vm.state.value.reader)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val held = workers.async { database.transaction("blocker") {
                entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            } }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            vm.position(reader.unit, 0, 0.8)
            viewModels.clear()
            assertTrue(progressInventory.hasRetained)
            release.countDown()
            waitFor { !progressInventory.hasRetained }
            runBlocking { withTimeout(5000) { held.await() } }
            assertEquals(0.8, runBlocking { progress.get(account.profileId, record.ref, record.unitId)!!.pageFraction!! }, 0.0)
        } finally { release.countDown(); workers.cancel() }
    }

    @Test fun offlineNovelIllustrationsRestoreExactPositionsAndCloseTheirOwnedSession() {
        val id = "image-sha256-" + "a".repeat(64)
        val body = "ab📚 cd"
        val revision = novelDocument(body).revision
        val record = saved(1, kind = MediaKind.NOVEL, body = body, illustrations = listOf(NovelIllustration(4, id, "Caption")))
        runBlocking { progress.save(account.profileId, record.ref, record.unitId, 500, 1000, false, 4, revision,
            account = account, novelImageAnchor = imageReadingAnchor(id, 0.4)) }
        waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.novel != null && !vm.state.value.busy }
        val reader = vm.state.value.novel!!
        assertEquals(imageReadingAnchor(id, 0.4), reader.imageAnchor)
        assertEquals(listOf(id), reader.images!!.pageIds); assertTrue(reader.images.pages.isEmpty())
        runBlocking { reader.images.loadPage(0).use { assertArrayEquals(png, it.file.readBytes()) } }
        vm.novelPosition(reader.unit, 4, 700, imageReadingAnchor(id, 0.8)); vm.back()
        waitFor { vm.state.value.novel == null && !vm.state.value.busy }
        try { runBlocking { reader.images.loadPage(0).close() }; fail("Closed novel kept its archive") } catch (_: IOException) { }
        vm.open(record); waitFor { vm.state.value.novel != null && !vm.state.value.busy }
        assertEquals(imageReadingAnchor(id, 0.8), vm.state.value.novel!!.imageAnchor)
    }

    @Test fun imageOnlyOfflineResumeUsesPortableFractionAndRetiredSessionsStayClosedAfterProfileReturn() {
        val ids = listOf("image-sha256-" + "a".repeat(64), "image-sha256-" + "b".repeat(64))
        val record = saved(1, kind = MediaKind.NOVEL, body = "", illustrations = ids.map { NovelIllustration(0, it, "") })
        runBlocking { progress.save(account.profileId, record.ref, record.unitId, 750, 1000, false, 0, novelDocument("").revision, account = account) }
        waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.novel != null && !vm.state.value.busy }
        val reader = vm.state.value.novel!!
        assertEquals(imageReadingAnchor(ids[1], 0.5), reader.imageAnchor)
        assertTrue(reader.document!!.hasContent)
        profile.value = "another-profile"
        waitFor { vm.state.value.account?.profileId == "another-profile" && vm.state.value.novel == null }
        profile.value = "profile"; waitFor { vm.state.value.account == account && vm.state.value.rows.size == 1 }
        try { runBlocking { reader.images!!.loadPage(1).close() }; fail("Retired novel archive reopened itself") } catch (_: IOException) { }
    }

    @Test fun profileSwitchClearsOldRowsAndClosesTheNativeArchive() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val retired = vm.state.value.reader!!
        profile.value = "another-profile"
        waitFor { vm.state.value.account?.profileId == "another-profile" && vm.state.value.reader == null }
        assertTrue(vm.state.value.rows.isEmpty())
        try { runBlocking { retired.loadPage(0).close() }; fail("Retired account still rendered") } catch (_: IOException) { }
        assertNotNull(runBlocking { downloads.get(account, record.id) })
    }

    @Test fun cleanupReceiptsKeepTheOpenReaderButChangedArtifactsStillRetireIt() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        val reader = vm.state.value.reader!!
        val attempted = runBlocking { downloads.updateCleanup(account, record, complete = false)!! }
        waitFor { vm.state.value.rows.single().cleanupAttemptedAt == attempted.cleanupAttemptedAt }
        assertSame(reader, vm.state.value.reader)
        val cleaned = runBlocking { downloads.updateCleanup(account, attempted, complete = true)!! }
        waitFor { !vm.state.value.rows.single().cleanupPending }
        assertSame(reader, vm.state.value.reader)
        runBlocking { reader.loadPage(0).use { assertArrayEquals(png, it.file.readBytes()) } }
        runBlocking { downloads.putMany(account, listOf(cleaned.copy(artifactSha256 = "d".repeat(64)))) }
        waitFor { vm.state.value.reader == null }
        try { runBlocking { reader.loadPage(0).close() }; fail("Changed artifact kept its archive session") }
        catch (_: IOException) { }
    }

    @Test fun removingDisplayedMetadataStillRetiresTheReader() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        runBlocking { downloads.remove(account, record.id) }
        waitFor { vm.state.value.reader == null && vm.state.value.rows.isEmpty() }
    }

    @Test fun missingSavedBytesFailExplicitlyAndNeverFallBackToNetwork() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        assertTrue(root().walkTopDown().single { it.name == "manifest.json" }.delete())
        vm.open(record); waitFor { !vm.state.value.busy && vm.state.value.message != null }
        assertNull(vm.state.value.reader)
        assertTrue(record.id in vm.state.value.unavailable)
        assertEquals(ReadingDownloadStatus.DONE, runBlocking { downloads.get(account, record.id)!!.status })
    }

    @Test fun failedProgressSaveKeepsTheReaderUntilTheUserRetriesSuccessfully() {
        val record = saved(1); waitFor { vm.state.value.rows.size == 1 }
        vm.open(record); waitFor { vm.state.value.reader != null && !vm.state.value.busy }
        database.writableDatabase.execSQL("CREATE TRIGGER reject_reader_position BEFORE INSERT ON reading_positions BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        vm.position(vm.state.value.reader!!.unit, 0, 0.5); vm.back()
        waitFor { vm.state.value.saveFailed && !vm.state.value.busy }
        assertNotNull(vm.state.value.reader)
        database.writableDatabase.execSQL("DROP TRIGGER reject_reader_position")
        vm.retrySave(); waitFor { !vm.state.value.saveFailed && !vm.state.value.busy }
        vm.back(); waitFor { vm.state.value.reader == null && !vm.state.value.busy }
        assertEquals(0.5, runBlocking { progress.get(account.profileId, record.ref, record.unitId)!!.pageFraction!! }, 0.00001)
    }

    @Test fun offlineNovelKeepsItsTextRevisionOffsetAndGroupWithoutSourceAccess() {
        val body = "First paragraph 📚.\n\n" + "A".repeat(9000)
        val styles = listOf(NovelInlineStyle(0, 15, bold = true))
        val record = saved(1, number = "1.5", kind = MediaKind.NOVEL, body = body, styles = styles)
        saved(2, number = "2.1", kind = MediaKind.NOVEL)
        waitFor { vm.state.value.rows.size == 2 }
        vm.open(record); waitFor { vm.state.value.novel != null && !vm.state.value.busy }
        val reader = vm.state.value.novel!!
        assertEquals(novelDocument(body).revision, reader.document!!.revision)
        assertEquals(styles, reader.document.styles)
        assertEquals(body.length, reader.document.length)
        assertEquals("", reader.unit.locator); assertEquals("2.1", reader.next!!.ordinal)
        repeat(20) { index ->
            vm.novelPosition(vm.state.value.novel!!.unit, 4096 + index, 512); vm.back()
            waitFor { vm.state.value.novel == null && !vm.state.value.busy }
            vm.open(record); waitFor { vm.state.value.novel != null && !vm.state.value.busy }
            assertEquals(4096 + index, vm.state.value.novel!!.offset)
        }
        profile.value = "another-profile"
        waitFor { vm.state.value.novel == null && vm.state.value.account?.profileId == "another-profile" }
    }

    @Test fun novelExportUsesSelectedEditionInReadingOrderAndDoesNotChangeDownloadsOrProgress() {
        val last = saved(1, number = "3", kind = MediaKind.NOVEL)
        val first = saved(2, number = "1.5", kind = MediaKind.NOVEL)
        val middle = saved(3, number = "2", kind = MediaKind.NOVEL)
        saved(4, group = "Other", kind = MediaKind.NOVEL)
        waitFor { vm.state.value.rows.size == 4 }
        vm.prepareExport(last); waitFor { !vm.state.value.busy && vm.state.value.exportChapters.isNotEmpty() }
        assertEquals(listOf(first.id, middle.id, last.id), vm.state.value.exportChapters.map { it.id })
        vm.export(setOf(last.id, middle.id), false)
        waitFor { !vm.state.value.busy && vm.state.value.exported != null }
        assertEquals(listOf(middle.id, last.id), exportedChapters.map { it.id }); assertFalse(exportedNumbers)
        assertNull(vm.state.value.exportProgress); assertTrue(vm.state.value.exportChapters.isEmpty())
        assertEquals(4L, runBlocking { downloads.count(account) })
        assertNull(runBlocking { progress.get(account.profileId, last.ref, last.unitId) })
    }

    @Test fun profileChangeRetiresTheExportSelectionBeforeItCanBeSubmitted() {
        val record = saved(1, kind = MediaKind.NOVEL)
        waitFor { vm.state.value.rows.size == 1 }
        vm.prepareExport(record); waitFor { !vm.state.value.busy && vm.state.value.exportChapters.isNotEmpty() }
        profile.value = "another-profile"
        waitFor { vm.state.value.account?.profileId == "another-profile" && vm.state.value.exportChapters.isEmpty() }
        vm.export(setOf(record.id), true)
        assertTrue(exportedChapters.isEmpty()); assertNull(vm.state.value.exported)
    }
}
