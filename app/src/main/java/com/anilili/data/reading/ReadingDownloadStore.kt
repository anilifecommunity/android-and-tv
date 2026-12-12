package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.extensionCanonical
import com.anilili.data.extensions.extensionSha256
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.serialization.json.*

/** A refreshed raw chapter id cannot orphan bytes fetched from the same bound locator/group. */
internal fun readingDownloadId(sourceOwnerKey: String, unit: SourceMediaUnit): String {
    return extensionSha256(readingDownloadIdentity(sourceOwnerKey, unit, includeLocator = true))
}

internal fun readingDownloadGroupId(sourceOwnerKey: String, unit: SourceMediaUnit): String =
    extensionSha256(readingDownloadIdentity(sourceOwnerKey, unit, includeLocator = false))

private fun readingDownloadIdentity(sourceOwnerKey: String, unit: SourceMediaUnit, includeLocator: Boolean): ByteArray {
    require(READING_DOWNLOAD_HASH.matches(sourceOwnerKey) && unit.media.sourceRef != null)
    require(unit.configurationSha256?.let(READING_DOWNLOAD_HASH::matches) == true)
    require(unit.media.kind in READING_DOWNLOAD_KINDS)
    require(unit.locator.length in 1..8192 && Charsets.UTF_8.newEncoder().canEncode(unit.locator))
    require(unit.scanlator == null || unit.scanlator.length <= 1024 && Charsets.UTF_8.newEncoder().canEncode(unit.scanlator))
    return extensionCanonical(buildJsonArray {
        add(sourceOwnerKey); add(storageJson.encodeToJsonElement(unit.media.target)); add(unit.configurationSha256)
        if (includeLocator) add(unit.locator)
        add(unit.scanlator?.let(::JsonPrimitive) ?: JsonNull)
    })
}

/** Device-only records share the existing transaction/account owner; file availability is verified separately. */
internal class ReadingDownloadStore(private val database: MediaDatabase) {
    private fun record(value: ReadingDownload) = LocalEntity(LocalCollection.READING_DOWNLOAD, storageJson.encodeToJsonElement(value).jsonObject)
    private fun LocalEntity.download() = storageJson.decodeFromJsonElement<ReadingDownload>(value)

    suspend fun get(account: AccountScope, id: String): ReadingDownload? {
        require(READING_DOWNLOAD_HASH.matches(id))
        return database.transaction(account.profileId) { requireAccountScope(account); entity(LocalCollection.READING_DOWNLOAD, id)?.download() }
    }

    suspend fun getMany(account: AccountScope, ids: List<String>): Map<String, ReadingDownload> {
        require(ids.size <= 20_000 && ids.all(READING_DOWNLOAD_HASH::matches))
        return database.transaction(account.profileId) {
            requireAccountScope(account)
            readingDownloadsByIds(ids).map { it.download() }.associateBy { it.id }
        }
    }

    /** At most two exact copies: callers must offer a choice instead of guessing an edition. */
    suspend fun forUnit(account: AccountScope, ref: MediaRef, unitId: String, hideAdult: Boolean): List<ReadingDownload> =
        database.transaction(account.profileId) {
            requireAccountScope(account)
            readingDownloadsForUnit(ref, unitId, hideAdult).map { it.download() }
        }

    suspend fun nextQueued(account: AccountScope): ReadingDownload? = database.transaction(account.profileId) {
        requireAccountScope(account)
        readingDownloads(1, status = ReadingDownloadStatus.QUEUED, oldestFirst = true).firstOrNull()?.download()
    }

    suspend fun siblings(account: AccountScope, record: ReadingDownload, hideAdult: Boolean): List<ReadingDownload> = database.transaction(account.profileId) {
        requireAccountScope(account)
        val current = entity(LocalCollection.READING_DOWNLOAD, record.id)?.download() ?: return@transaction emptyList()
        if (current.status != ReadingDownloadStatus.DONE || hideAdult && current.isAdult == true) return@transaction emptyList()
        if (current.groupId == null) listOf(current) else readingDownloadSiblings(current, hideAdult).map { it.download() }
    }

    suspend fun page(account: AccountScope, offset: Int = 0, limit: Int = 100, status: ReadingDownloadStatus? = null, hideAdult: Boolean = false): List<ReadingDownload> =
        database.transaction(account.profileId) { requireAccountScope(account); readingDownloads(limit, offset, status, hideAdult).map { it.download() } }

    suspend fun count(account: AccountScope, kind: MediaKind? = null, status: ReadingDownloadStatus? = null, hideAdult: Boolean = false): Long =
        database.transaction(account.profileId) { requireAccountScope(account); readingDownloadCount(kind, status, hideAdult) }

    suspend fun pendingCleanup(account: AccountScope): List<ReadingDownload> = database.transaction(account.profileId) {
        requireAccountScope(account); pendingReadingCleanup().map { it.download() }
    }

    /** Compare the exact row so a late cleanup cannot recreate a deleted or replaced chapter. */
    suspend fun updateCleanup(account: AccountScope, expected: ReadingDownload, complete: Boolean): ReadingDownload? = database.transaction(account.profileId) {
        requireAccountScope(account)
        val current = entity(LocalCollection.READING_DOWNLOAD, expected.id)?.download()
        if (current == null || current != expected || current.status != ReadingDownloadStatus.DONE || !current.cleanupPending) return@transaction null
        current.copy(cleanupPending = !complete, cleanupAttemptedAt = maxOf(current.cleanupAttemptedAt.coerceAtMost(Long.MAX_VALUE - 1) + 1, System.currentTimeMillis()))
            .also { put(record(it)) }
    }

    suspend fun putMany(account: AccountScope, downloads: List<ReadingDownload>) {
        require(downloads.size <= 20_000)
        database.transaction(account.profileId) { requireAccountScope(account); downloads.forEach { put(record(it)) } }
    }

    /** The owned-file coordinator closes/deletes its verified chapter before removing this metadata. */
    suspend fun remove(account: AccountScope, id: String) {
        require(READING_DOWNLOAD_HASH.matches(id))
        database.transaction(account.profileId) { requireAccountScope(account); remove(LocalCollection.READING_DOWNLOAD, id) }
    }

    suspend fun removeMany(account: AccountScope, ids: List<String>) {
        require(ids.size <= 1000 && ids.all(READING_DOWNLOAD_HASH::matches))
        database.transaction(account.profileId) { requireAccountScope(account); ids.forEach { remove(LocalCollection.READING_DOWNLOAD, it) } }
    }

    /** Run before starting workers; bounded batches allow foreground work between startup recovery transactions. */
    suspend fun recoverInterruptedBatch(account: AccountScope): List<ReadingDownload> = database.transaction(account.profileId) {
        requireAccountScope(account)
        val interrupted = readingDownloads(500, status = ReadingDownloadStatus.QUEUED) + readingDownloads(500, status = ReadingDownloadStatus.DOWNLOADING)
        interrupted.map { it.download().copy(status = ReadingDownloadStatus.FAILED, failure = null) }.also { rows -> rows.forEach { put(record(it)) } }
    }
}
