package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceWorkCancelled
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ReadingDownloadException(val reason: ReadingDownloadFailure) : IllegalStateException("Reading download failed")
internal class ReadingDownloadActivity(val account: AccountScope, val record: ReadingDownload)

/** One foreground chapter owner. The existing file/transport owners perform bounded page work. */
internal class ReadingDownloadQueue(
    private val store: ReadingDownloadStore,
    private val jobs: ReadingDownloadJobs,
    private val account: suspend () -> AccountScope,
    private val verify: suspend (AccountScope) -> Unit,
    private val paused: StateFlow<Boolean>,
    invalidations: StateFlow<*>,
    private val execute: suspend (AccountScope, ReadingDownload, ReadingDownloadJob, suspend (ReadingDownload) -> Unit) -> ReadingDownload,
    private val discard: suspend (AccountScope, ReadingDownload) -> Unit,
    private val recover: suspend (AccountScope, ReadingDownload) -> ReadingDownload?,
    private val committed: suspend (AccountScope, ReadingDownload) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val activeLock = Any()
    private class Running(val owner: AccountScope, val id: String, val job: Job)
    private var running: Running? = null
    private var recovery = true
    private var canceling = false
    private val _active = MutableStateFlow<ReadingDownloadActivity?>(null)
    val active = _active.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()

    init {
        val initialRevision = invalidations.value
        scope.launch {
            var revision = initialRevision
            combine(invalidations, paused) { _, _ -> Unit }.collect {
                operations.withLock {
                    val current = invalidations.value
                    synchronized(activeLock) {
                        if (current != revision || paused.value && running?.job?.isActive == true) {
                            recovery = true
                            running?.job?.cancel(); _active.value = null
                        }
                    }
                    revision = current
                }
                wake.trySend(Unit)
            }
        }
        scope.launch {
            for (ignored in wake) {
                while (isActive && !paused.value) {
                    val selected = try { operations.withLock {
                        if (canceling || paused.value) return@withLock null
                        val owner = account(); verify(owner)
                        if (recovery) { restore(owner); recovery = false }
                        val record = store.nextQueued(owner) ?: return@withLock null
                        val worker = scope.launch(start = CoroutineStart.LAZY) { download(owner, record) }
                        val selected = Running(owner, record.id, worker)
                        synchronized(activeLock) { running = selected }
                        worker.start()
                        _message.value = null
                        selected
                    } } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { _message.value = "Reading downloads are unavailable. Check your profile and storage, then retry."; null }
                    if (selected == null) break
                    selected.job.join()
                    synchronized(activeLock) { if (running === selected) running = null }
                }
            }
        }
        wake.trySend(Unit)
    }

    suspend fun enqueue(owner: AccountScope, sourceOwnerKey: String, route: String, seriesTitle: String,
        units: List<SourceMediaUnit>, isAdult: Boolean?): Int = withContext(Dispatchers.IO) { operations.withLock {
        verify(owner)
        check(!canceling)
        if (recovery && synchronized(activeLock) { running?.job?.isCompleted != false }) { restore(owner); recovery = false }
        require(units.size in 1..20_000 && units.all { it.profileId == owner.profileId && it.unavailable == null })
        val unique = units.associateBy { readingDownloadId(sourceOwnerKey, it) }
        val existing = store.getMany(owner, unique.keys.toList())
        val now = System.currentTimeMillis()
        val rows = unique.entries.mapIndexedNotNull { index, (id, unit) ->
            val previous = existing[id]
            if (previous?.isActive == true || previous?.status == ReadingDownloadStatus.DONE) null
            else ReadingDownload(id, unit.media, unit.unitId, sourceOwnerKey, seriesTitle, unit.title, ReadingDownloadStatus.QUEUED,
                previous?.folderId ?: UUID.randomUUID().toString().replace("-", ""), previous?.createdAt ?: now + index,
                sourceOrdinal = unit.ordinal, isAdult = isAdult, groupId = readingDownloadGroupId(sourceOwnerKey, unit)) to
                ReadingDownloadJob(route, unit.locator, requireNotNull(unit.configurationSha256), unit.scanlator)
        }
        val pending = store.count(owner, status = ReadingDownloadStatus.QUEUED) + store.count(owner, status = ReadingDownloadStatus.DOWNLOADING)
        require(pending + rows.size <= 20_000) { "Reading download queue is full" }
        var committed = false
        try {
            rows.forEach { (record, job) -> jobs.save(owner, record, job) }
            verify(owner)
            if (rows.isNotEmpty()) store.putMany(owner, rows.map { it.first })
            committed = true
        } finally {
            if (!committed) withContext(NonCancellable) {
                rows.filter { it.first.id !in existing }.forEach { runCatching { jobs.remove(owner, it.first) } }
            }
        }
        wake.trySend(Unit)
        rows.size
    } }

    private suspend fun restore(owner: AccountScope) {
        while (true) {
            verify(owner)
            if (store.recoverInterruptedBatch(owner).isEmpty()) break
            currentCoroutineContext().ensureActive()
        }
        var offset = 0
        while (true) {
            val rows = store.page(owner, offset, 500, ReadingDownloadStatus.FAILED)
            if (rows.isEmpty()) break
            val ready = rows.filter { it.failure == null }
            val recovered = ready.map { record ->
                verify(owner)
                try { recover(owner, record) ?: run { jobs.load(owner, record); record.copy(status = ReadingDownloadStatus.QUEUED) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { verify(owner); record.copy(failure = ReadingDownloadFailure.BINDING_CHANGED) }
            }
            verify(owner)
            if (recovered.isNotEmpty()) store.putMany(owner, recovered)
            recovered.filter { it.status == ReadingDownloadStatus.DONE }.forEach { finishCleanup(owner, it) }
            offset += rows.size - recovered.count { it.status != ReadingDownloadStatus.FAILED }
        }
        for (record in store.pendingCleanup(owner)) {
            if (paused.value) break
            verify(owner)
            finishCleanup(owner, record)
        }
    }

    private suspend fun finishCleanup(owner: AccountScope, record: ReadingDownload) {
        try {
            val attempted = store.updateCleanup(owner, record, complete = false) ?: return
            committed(owner, attempted)
            verify(owner)
            store.updateCleanup(owner, attempted, complete = true)
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { _message.value = "The chapter is saved, but temporary-file cleanup needs another try. Reopen reading downloads when storage is available." }
    }

    private suspend fun download(owner: AccountScope, initial: ReadingDownload) {
        var record = initial.copy(status = ReadingDownloadStatus.DOWNLOADING, pageCount = 0, pagesDone = 0, bytes = 0, failure = null)
        var writtenAt = 0L
        val progressLock = Mutex()
        var published = false
        try {
            verify(owner)
            store.putMany(owner, listOf(record)); _active.value = ReadingDownloadActivity(owner, record)
            val recovered = recover(owner, record)
            val job = if (recovered == null) try { jobs.load(owner, record) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { throw ReadingDownloadException(ReadingDownloadFailure.BINDING_CHANGED) } else null
            val finished = recovered ?: execute(owner, record, requireNotNull(job)) { progress -> progressLock.withLock {
                currentCoroutineContext().ensureActive(); verify(owner)
                check(progress.id == initial.id && progress.status == ReadingDownloadStatus.DOWNLOADING)
                record = progress.copy(pagesDone = maxOf(record.pagesDone, progress.pagesDone), bytes = maxOf(record.bytes, progress.bytes))
                _active.value = ReadingDownloadActivity(owner, record)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - writtenAt >= 500) { store.putMany(owner, listOf(record)); writtenAt = now }
            } }
            verify(owner)
            check(finished.id == initial.id && finished.status == ReadingDownloadStatus.DONE)
            store.putMany(owner, listOf(finished))
            published = true
            finishCleanup(owner, finished)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (!published) runCatching { store.putMany(owner, listOf(record.copy(status = ReadingDownloadStatus.FAILED, failure = null))) }
                if (cancelled is SourceWorkCancelled) {
                    operations.withLock { recovery = true }
                    delay(250); wake.trySend(Unit)
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            val reason = (failure as? ReadingDownloadException)?.reason ?: ReadingDownloadFailure.SOURCE
            withContext(NonCancellable) {
                val retired = runCatching { verify(owner) }.isFailure
                if (!published) runCatching { store.putMany(owner, listOf(record.copy(status = ReadingDownloadStatus.FAILED, failure = if (retired) null else reason))) }
            }
        } finally { _active.value = null }
    }

    suspend fun cancel(owner: AccountScope, id: String, deleteCompleted: Boolean = false) {
        var acquired = false
        try {
            val previous = operations.withLock {
                verify(owner); check(!canceling); canceling = true; acquired = true
                synchronized(activeLock) { running?.takeIf { it.owner == owner && it.id == id }?.job?.also { it.cancel() } }
            }
            previous?.join()
            operations.withLock {
                verify(owner)
                store.get(owner, id)?.takeIf { deleteCompleted || it.status != ReadingDownloadStatus.DONE }
                    ?.let { record -> discard(owner, record); jobs.remove(owner, record); store.remove(owner, id) }
            }
        } finally {
            if (acquired) withContext(NonCancellable) { operations.withLock { canceling = false }; wake.trySend(Unit) }
        }
    }

    suspend fun retry(owner: AccountScope, id: String) = operations.withLock {
        verify(owner)
        check(!canceling)
        val record = store.get(owner, id) ?: return@withLock
        if (record.status != ReadingDownloadStatus.FAILED) return@withLock
        jobs.load(owner, record)
        store.putMany(owner, listOf(record.copy(status = ReadingDownloadStatus.QUEUED, failure = null)))
        wake.trySend(Unit)
    }

    suspend fun cancelAll(owner: AccountScope) {
        var acquired = false
        try {
            val previous = operations.withLock {
                verify(owner); check(!canceling); canceling = true; acquired = true
                synchronized(activeLock) { running?.takeIf { it.owner == owner }?.also { it.job.cancel() } }
            }
            previous?.job?.join()
            operations.withLock {
                verify(owner)
                previous?.let { store.get(owner, it.id) }?.takeIf { it.status != ReadingDownloadStatus.DONE }
                    ?.let { discard(owner, it); jobs.remove(owner, it); store.remove(owner, it.id) }
                for (status in listOf(ReadingDownloadStatus.QUEUED, ReadingDownloadStatus.DOWNLOADING)) {
                    while (true) {
                        val batch = store.page(owner, limit = 500, status = status)
                        if (batch.isEmpty()) break
                        batch.forEach { discard(owner, it); jobs.remove(owner, it) }
                        store.removeMany(owner, batch.map { it.id })
                    }
                }
            }
        } finally {
            if (acquired) withContext(NonCancellable) { operations.withLock { canceling = false }; wake.trySend(Unit) }
        }
    }

    override fun close() { scope.cancel(); wake.close() }
    suspend fun shutdown() { close(); scope.coroutineContext.job.join() }
}
