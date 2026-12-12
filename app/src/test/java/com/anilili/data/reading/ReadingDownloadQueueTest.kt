package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingDownloadQueueTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: ReadingDownloadStore
    private lateinit var jobs: ReadingDownloadJobs
    private val queues = mutableListOf<ReadingDownloadQueue>()
    private val paused = MutableStateFlow(true)
    private val invalidations = MutableStateFlow(0)
    private val owner = AccountScope("profile", null)
    private var current = owner
    @Volatile private var retireAfterCheck = false
    private val sourceOwner = "a".repeat(64)
    private fun units(count: Int): List<SourceMediaUnit> {
        val source = MediaSourceRef("quickjs", "repository", "source", "title", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
        return List(count) { index -> SourceMediaUnit(owner.profileId, "d".repeat(64), ref, "unit-$index", "https://source.example/chapter/$index",
            "Chapter $index", "$index.5", null, "Group", null, null, null, null, null) }
    }
    private suspend fun verify(account: AccountScope) {
        check(account == current)
        database.transaction(account.profileId) { requireAccountScope(account) }
        if (retireAfterCheck) { retireAfterCheck = false; current = AccountScope("another-profile", null); invalidations.value++ }
    }
    private fun queue(discard: suspend (AccountScope, ReadingDownload) -> Unit = { _, _ -> },
        recover: suspend (AccountScope, ReadingDownload) -> ReadingDownload? = { _, _ -> null },
        committed: suspend (AccountScope, ReadingDownload) -> Unit = { _, _ -> },
        execute: suspend (AccountScope, ReadingDownload, ReadingDownloadJob, suspend (ReadingDownload) -> Unit) -> ReadingDownload = { _, _, _, _ -> awaitCancellation() }) =
        ReadingDownloadQueue(store, jobs, { current }, ::verify, paused, invalidations, execute, discard, recover, committed).also(queues::add)
    private suspend fun queued(queue: ReadingDownloadQueue, chapters: List<SourceMediaUnit>) =
        queue.enqueue(owner, sourceOwner, "download", "Series", chapters, false)
    private fun done(record: ReadingDownload) = record.copy(status = ReadingDownloadStatus.DONE, pageCount = 1, pagesDone = 1, bytes = 1, artifactSha256 = "e".repeat(64))
    private suspend fun waitCount(status: ReadingDownloadStatus, count: Long, account: AccountScope = owner) {
        withTimeout(5000) { database.changes.first { store.count(account, status = status) == count } }
    }
    @Before fun start() {
        context.deleteDatabase("reading-queue.db"); File(context.filesDir, "reading-download-jobs").deleteRecursively()
        database = MediaDatabase(context, "reading-queue.db"); store = ReadingDownloadStore(database)
        jobs = ReadingDownloadJobs(context, ::verify)
    }
    @After fun stop() = runBlocking {
        queues.forEach { it.shutdown() }; database.close()
        File(context.filesDir, "reading-download-jobs").deleteRecursively()
        Unit
    }

    @Test fun largeBatchWritesOnceKeepsOrderAndDeduplicatesBeforeStarting() = runBlocking<Unit> {
        val queue = queue(); val chapters = units(500)
        val before = database.changes.value
        assertEquals(500, queued(queue, chapters))
        assertEquals(before + 1, database.changes.value)
        assertEquals(0, queued(queue, chapters)); assertEquals(before + 1, database.changes.value)
        assertEquals(500L, store.count(owner, status = ReadingDownloadStatus.QUEUED))
        assertEquals("Chapter 0", store.nextQueued(owner)?.title)
        val values = store.page(owner, limit = 1000)
        assertEquals(500, values.map { it.createdAt }.distinct().size)
        assertEquals(listOf("Chapter 0", "Chapter 1", "Chapter 2"), values.sortedBy { it.createdAt }.take(3).map { it.title })
        queue.cancelAll(owner)
        assertEquals(0L, store.count(owner)); assertTrue(File(context.filesDir, "reading-download-jobs").listFiles().orEmpty().isEmpty())
    }

    @Test fun chapterExecutionIsSerialAndCompletedItemsAreNotQueuedAgain() = runBlocking<Unit> {
        val active = AtomicInteger(); val maximum = AtomicInteger(); val started = Channel<String>(Channel.UNLIMITED)
        val queue = queue { _, record, job, progress ->
            val count = active.incrementAndGet(); maximum.updateAndGet { maxOf(it, count) }
            try {
                started.send(record.title); assertEquals(record.unitId, job.unit(owner, record).unitId)
                progress(record.copy(pageCount = 1, pagesDone = 1, bytes = 1)); done(record)
            } finally { active.decrementAndGet() }
        }
        queued(queue, units(3)); paused.value = false
        waitCount(ReadingDownloadStatus.DONE, 3)
        assertEquals(listOf("Chapter 0", "Chapter 1", "Chapter 2"), List(3) { started.receive() })
        assertEquals(1, maximum.get()); assertEquals(0, queued(queue, units(3)))
        queue.cancelAll(owner); assertEquals(3L, store.count(owner, status = ReadingDownloadStatus.DONE))
    }

    @Test fun cancellationJoinsTheWorkerBeforeCleanupAndRetainsReadingProgress() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val released = AtomicBoolean()
        val queue = queue(discard = { _, _ -> assertTrue(released.get()) }) { _, _, _, _ ->
            entered.complete(Unit)
            try { awaitCancellation() } finally { released.set(true) }
        }
        val chapter = units(1).single()
        ReadingProgressStore(database).save(owner.profileId, chapter.media, chapter.unitId, 2, 8, privateSession = false, account = owner)
        queued(queue, listOf(chapter)); paused.value = false
        withTimeout(5000) { entered.await() }
        queue.cancel(owner, readingDownloadId(sourceOwner, chapter))
        assertEquals(0L, store.count(owner))
        assertNotNull(ReadingProgressStore(database).get(owner.profileId, chapter.media, chapter.unitId))
    }

    @Test fun pausingRetiresTheChapterAndResumingDoesNotRetireItsReplacement() = runBlocking<Unit> {
        val attempts = AtomicInteger(); val started = CompletableDeferred<Unit>(); val retired = CompletableDeferred<Unit>()
        val queue = queue { _, record, _, _ ->
            if (attempts.incrementAndGet() == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { retired.complete(Unit) }
            }
            done(record)
        }
        queued(queue, units(1))
        withTimeout(5000) { paused.subscriptionCount.first { it > 0 } }
        paused.value = false
        withTimeout(5000) { started.await() }
        paused.value = true
        withTimeout(5000) { retired.await() }
        waitCount(ReadingDownloadStatus.FAILED, 1)
        paused.value = false
        waitCount(ReadingDownloadStatus.DONE, 1)
        assertEquals(2, attempts.get())
    }

    @Test fun enqueueDuringRetirementWaitsForTheOldWriterBeforeRecoveringItsRecord() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val retiring = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val queue = queue { _, record, _, _ ->
            if (attempts.incrementAndGet() == 1) {
                entered.complete(Unit)
                try { awaitCancellation() }
                finally { retiring.complete(Unit); withContext(NonCancellable) { release.await() } }
            }
            done(record)
        }
        try {
            queued(queue, units(1))
            withTimeout(5000) { paused.subscriptionCount.first { it > 0 } }
            paused.value = false; withTimeout(5000) { entered.await() }
            paused.value = true; withTimeout(5000) { retiring.await() }
            val before = database.changes.value
            assertEquals(1, queued(queue, units(2)))
            assertEquals(before + 1, database.changes.value)
            assertEquals(1L, store.count(owner, status = ReadingDownloadStatus.DOWNLOADING))
            release.complete(Unit); waitCount(ReadingDownloadStatus.FAILED, 1)
            paused.value = false; waitCount(ReadingDownloadStatus.DONE, 2)
            assertEquals(3, attempts.get())
        } finally { release.complete(Unit) }
    }

    @Test fun completeQueuedBatchSurvivesRestartAndPermanentFailureNeedsRetry() = runBlocking<Unit> {
        val first = queue(); queued(first, units(2)); first.shutdown()
        val attempts = AtomicInteger()
        val second = queue { _, record, _, _ ->
            if (record.title == "Chapter 0" && attempts.incrementAndGet() == 1) throw ReadingDownloadException(ReadingDownloadFailure.STORAGE)
            done(record)
        }
        paused.value = false
        waitCount(ReadingDownloadStatus.FAILED, 1); waitCount(ReadingDownloadStatus.DONE, 1)
        val failed = store.page(owner, status = ReadingDownloadStatus.FAILED).single()
        assertEquals(ReadingDownloadFailure.STORAGE, failed.failure)
        assertEquals(1, attempts.get())
        second.retry(owner, failed.id); waitCount(ReadingDownloadStatus.DONE, 2)
        assertEquals(2, attempts.get())
    }

    @Test fun profileChangeRetiresOldWorkWithoutStartingItInTheNewProfile() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val retired = CompletableDeferred<Unit>()
        val queue = queue { _, _, _, _ -> entered.complete(Unit); try { awaitCancellation() } finally { retired.complete(Unit) } }
        queued(queue, units(1)); paused.value = false
        withTimeout(5000) { entered.await() }
        current = AccountScope("another-profile", null); invalidations.value++
        withTimeout(5000) { retired.await(); queue.active.first { it == null } }
        assertEquals(0L, store.count(current))
        assertEquals(1L, store.count(owner))
    }

    @Test fun cleanupFailureKeepsCommittedDownloadsAndRollbackNeverCleansInputs() = runBlocking<Unit> {
        val cleanupCalls = AtomicInteger()
        val first = queue(committed = { _, _ -> cleanupCalls.incrementAndGet(); throw java.io.IOException("fixture") }) { _, record, _, _ -> done(record) }
        queued(first, units(1)); paused.value = false
        waitCount(ReadingDownloadStatus.DONE, 1)
        withTimeout(5000) { first.message.first { it != null } }
        assertEquals(1, cleanupCalls.get()); first.shutdown()
        paused.value = true
        val row = store.page(owner).single()
        store.remove(owner, row.id)
        database.writableDatabase.execSQL("CREATE TRIGGER reject_done BEFORE UPDATE ON reading_downloads WHEN NEW.download_status='done' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        cleanupCalls.set(0)
        val second = queue(committed = { _, _ -> cleanupCalls.incrementAndGet() }) { _, record, _, _ -> done(record) }
        queued(second, units(1)); paused.value = false
        withTimeout(5000) { database.changes.first { store.page(owner).singleOrNull()?.failure == ReadingDownloadFailure.SOURCE } }
        assertEquals(0, cleanupCalls.get())
        assertEquals(ReadingDownloadFailure.SOURCE, store.page(owner).single().failure)
    }

    @Test fun retirementDuringRecoveryDoesNotConvertTheOldQueueIntoPermanentFailures() = runBlocking<Unit> {
        val first = queue(); queued(first, units(20)); first.shutdown()
        val second = queue()
        retireAfterCheck = true; paused.value = false
        withTimeout(5000) { invalidations.first { it > 0 } }
        second.shutdown()
        assertTrue(store.page(owner).all { it.failure == null })
        assertEquals(20L, store.count(owner)); assertEquals(0L, store.count(current))
    }

    @Test fun publishedArtifactsRecoverEvenWhenThePrivateLocatorJobIsGone() = runBlocking<Unit> {
        val first = queue(); queued(first, units(2)); first.shutdown()
        val published = store.page(owner).single { it.title == "Chapter 0" }
        jobs.remove(owner, published)
        val calls = AtomicInteger()
        queue(recover = { _, row -> if (row.id == published.id) done(row) else null }) { _, row, _, _ -> calls.incrementAndGet(); done(row) }
        paused.value = false
        waitCount(ReadingDownloadStatus.DONE, 2)
        assertEquals(1, calls.get())
        assertTrue(store.page(owner).all { it.failure == null })
    }

    @Test fun cleanupRetriesOldChaptersFairlyAcrossRestartsAndSkipsSuccessfulWork() = runBlocking<Unit> {
        val rows = units(205).mapIndexed { index, unit -> done(ReadingDownload(
            readingDownloadId(sourceOwner, unit), unit.media, unit.unitId, sourceOwner, "Series", unit.title,
            ReadingDownloadStatus.QUEUED, index.toString(16).padStart(32, '0'), index.toLong())) }
        store.putMany(owner, rows)
        val calls = mutableListOf<String>()
        val attempts = Channel<Unit>(Channel.UNLIMITED)
        suspend fun runRecovery(completed: Int, expectedCalls: Int) {
            paused.value = true
            val before = synchronized(calls) { calls.size }
            val next = queue(committed = { _, row ->
                synchronized(calls) { calls.add(row.id) }
                try { if (row.id == rows.first().id) throw java.io.IOException("fixture") }
                finally { attempts.send(Unit) }
            })
            paused.value = false
            withTimeout(5000) {
                repeat(expectedCalls - before) { attempts.receive() }
                database.changes.first { store.get(owner, rows[completed].id)?.cleanupPending == false }
            }
            next.shutdown()
            assertEquals(completed, store.page(owner, limit = 500).count { !it.cleanupPending })
        }
        runRecovery(99, 100)
        assertEquals(rows.take(100).map { it.id }, calls.toList())
        runRecovery(199, 200)
        assertEquals(rows.take(200).map { it.id }, calls.toList())
        runRecovery(204, 206)
        assertTrue(rows.all { row -> calls.contains(row.id) })
        assertTrue(calls.groupingBy { it }.eachCount().filterKeys { it != rows.first().id }.values.all { it == 1 })
        assertEquals(rows.first().id, store.pendingCleanup(owner).single().id)
        assertTrue(store.page(owner, limit = 500).all { it.status == ReadingDownloadStatus.DONE && it.failure == null })
    }
}
