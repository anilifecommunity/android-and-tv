package com.anilili.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal enum class ReadingDownloadStatus {
    @SerialName("queued") QUEUED,
    @SerialName("downloading") DOWNLOADING,
    @SerialName("done") DONE,
    @SerialName("failed") FAILED,
}

@Serializable
internal enum class ReadingDownloadFailure { NETWORK, SOURCE, STORAGE, INVALID, BLOCKED, RATE_LIMITED, UNSUPPORTED, BINDING_CHANGED }

/** Device-only metadata. Locators, headers, destination paths and chapter bytes have separate private owners. */
@Serializable
internal data class ReadingDownload(
    val id: String, val ref: MediaRef, val unitId: String, val sourceOwnerKey: String,
    val seriesTitle: String, val title: String, val status: ReadingDownloadStatus, val folderId: String, val createdAt: Long,
    val sourceOrdinal: String? = null, val pageCount: Int = 0, val pagesDone: Int = 0, val bytes: Long = 0,
    val artifactSha256: String? = null, val failure: ReadingDownloadFailure? = null, val isAdult: Boolean? = null, val groupId: String? = null,
    val cleanupPending: Boolean = true, val cleanupAttemptedAt: Long = 0,
) {
    init {
        require(ref.kind in READING_DOWNLOAD_KINDS && ref.sourceRef != null)
        MediaUnitRef(ref.target, unitId)
        require(READING_DOWNLOAD_HASH.matches(id) && READING_DOWNLOAD_HASH.matches(sourceOwnerKey))
        require(READING_DOWNLOAD_FOLDER.matches(folderId))
        require(groupId == null || READING_DOWNLOAD_HASH.matches(groupId))
        require(cleanupAttemptedAt >= 0)
        require(listOf(seriesTitle, title).all { it.length in 1..1024 && Charsets.UTF_8.newEncoder().canEncode(it) })
        require(sourceOrdinal == null || sourceOrdinal.length <= 128 && Charsets.UTF_8.newEncoder().canEncode(sourceOrdinal))
        require(pageCount >= 0 && pagesDone in 0..pageCount && bytes >= 0 && createdAt >= 0)
        require(ref.kind != MediaKind.NOVEL || pageCount == 0 && pagesDone == 0)
        require(failure == null || status == ReadingDownloadStatus.FAILED)
        require(artifactSha256 == null || status == ReadingDownloadStatus.DONE && READING_DOWNLOAD_HASH.matches(artifactSha256))
        if (status == ReadingDownloadStatus.DONE) require(artifactSha256 != null && bytes > 0 &&
            (ref.kind == MediaKind.NOVEL || pageCount > 0 && pagesDone == pageCount))
    }
    val isActive: Boolean get() = status == ReadingDownloadStatus.QUEUED || status == ReadingDownloadStatus.DOWNLOADING
    val progress: Double get() = if (status == ReadingDownloadStatus.DONE) 1.0 else if (pageCount == 0) 0.0 else pagesDone.toDouble() / pageCount
    override fun toString() = "ReadingDownload"
}

internal val READING_DOWNLOAD_HASH = Regex("[0-9a-f]{64}")
/** Cleanup receipts leave the chapter's bytes and access identity unchanged. */
internal fun ReadingDownload.withoutCleanupReceipt() = copy(cleanupPending = true, cleanupAttemptedAt = 0)
internal val READING_DOWNLOAD_KINDS = setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)
internal val READING_DOWNLOAD_FOLDER = Regex("[0-9a-f]{32}")
