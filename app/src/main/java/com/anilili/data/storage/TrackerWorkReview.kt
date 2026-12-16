package com.anilili.data.storage

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.util.UUID
import kotlinx.serialization.json.JsonObject

internal enum class TrackerWorkReason { UNKNOWN_ORIGIN, INVALID_INPUT, SIGNED_OUT, ORIGIN_CHANGED, UNMAPPED, RETRY_LIMIT, REJECTED, DISCARDED, TRANSFERRED }

/** Only safe operation fields, never WorkManager's arbitrary raw input or provider credentials. */
internal data class TrackerWorkReceipt(val workId: String, val profile: String?, val scopeKey: String?,
    val loginKey: String?, val payload: JsonObject) {
    init {
        require(UUID.fromString(workId).toString() == workId)
        require(listOf(profile, scopeKey, loginKey).all { it == null } || listOf(profile, scopeKey, loginKey).all { it != null })
        profile?.let(::validateLocalId)
        scopeKey?.let { require(TRACKER_KEY_PATTERN.matches(it)) }
        loginKey?.let { require(TRACKER_KEY_PATTERN.matches(it)) }
        require(payload.toString().toByteArray(Charsets.UTF_8).size <= 2048)
    }
    override fun toString() = "TrackerWorkReceipt"
}

internal data class TrackerWorkReview(val sequence: Long, val receipt: TrackerWorkReceipt,
    val reason: TrackerWorkReason, val revision: Long) {
    override fun toString() = "TrackerWorkReview"
}

internal class TrackerReviewChange<T>(val value: T, val changed: Boolean)

internal fun createTrackerWorkReviewTable(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE tracker_work_review (sequence INTEGER PRIMARY KEY AUTOINCREMENT, work_id TEXT NOT NULL UNIQUE, profile_id TEXT, scope_key TEXT, login_key TEXT, payload TEXT NOT NULL CHECK(length(payload) BETWEEN 2 AND 2048), reason TEXT NOT NULL, revision INTEGER NOT NULL DEFAULT 1 CHECK(revision>0), CHECK((profile_id IS NULL AND scope_key IS NULL AND login_key IS NULL) OR (profile_id IS NOT NULL AND scope_key IS NOT NULL AND login_key IS NOT NULL)))")
    db.execSQL("CREATE INDEX tracker_work_review_owner ON tracker_work_review(profile_id, sequence)")
}

private val REVIEW_COLUMNS = arrayOf("sequence", "work_id", "profile_id", "scope_key", "login_key", "payload", "reason", "revision")
private fun Cursor.review() = TrackerWorkReview(getLong(0), TrackerWorkReceipt(getString(1),
    if (isNull(2)) null else getString(2), if (isNull(3)) null else getString(3), if (isNull(4)) null else getString(4),
    storageJson.parseToJsonElement(getString(5)) as JsonObject), TrackerWorkReason.valueOf(getString(6)), getLong(7))

internal suspend fun MediaDatabase.trackerWorkReceipt(workId: String): TrackerWorkReview? = trackerReviewTransaction {
    val row = query("tracker_work_review", REVIEW_COLUMNS, "work_id=?", arrayOf(workId), null, null, null).use {
        if (it.moveToFirst()) it.review() else null
    }
    TrackerReviewChange(row, false)
}

/** Durable before acknowledging the old scheduling signal. Replays cannot undo an explicit discard. */
internal suspend fun MediaDatabase.retainTrackerWork(receipt: TrackerWorkReceipt, reason: TrackerWorkReason): TrackerWorkReview = trackerReviewTransaction {
    require(reason !in setOf(TrackerWorkReason.DISCARDED, TrackerWorkReason.TRANSFERRED))
    val previous = query("tracker_work_review", REVIEW_COLUMNS, "work_id=?", arrayOf(receipt.workId), null, null, null).use {
        if (it.moveToFirst()) it.review() else null
    }
    if (previous != null) {
        check(previous.receipt == receipt) { "Tracker work identity changed" }
        TrackerReviewChange(previous, false)
    } else {
        val sequence = insertOrThrow("tracker_work_review", null, ContentValues().apply {
            put("work_id", receipt.workId); put("profile_id", receipt.profile); put("scope_key", receipt.scopeKey)
            put("login_key", receipt.loginKey); put("payload", receipt.payload.toString()); put("reason", reason.name)
        })
        TrackerReviewChange(TrackerWorkReview(sequence, receipt, reason, 1), true)
    }
}

/** Null owner means genuinely unowned historical work, never the current profile by inference. */
internal suspend fun MediaDatabase.trackerWorkReviews(profile: String?, after: Long = 0, limit: Int = 40): List<TrackerWorkReview> = trackerReviewTransaction {
    require(after >= 0 && limit in 1..100)
    profile?.let(::validateLocalId)
    val owner = if (profile == null) "profile_id IS NULL" else "profile_id=?"
    val args = if (profile == null) arrayOf(after.toString(), TrackerWorkReason.DISCARDED.name, TrackerWorkReason.TRANSFERRED.name)
        else arrayOf(profile, after.toString(), TrackerWorkReason.DISCARDED.name, TrackerWorkReason.TRANSFERRED.name)
    val rows = query("tracker_work_review", REVIEW_COLUMNS, "$owner AND sequence>? AND reason NOT IN (?,?)", args,
        null, null, "sequence", limit.toString()).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.review()) } }
    TrackerReviewChange(rows, false)
}

/** Compare-and-set keeps a stale review dialog from discarding a changed decision. */
internal suspend fun MediaDatabase.discardTrackerWork(expected: TrackerWorkReview): Boolean = trackerReviewTransaction {
    val changed = settleTrackerWork(expected, TrackerWorkReason.DISCARDED)
    TrackerReviewChange(changed, changed)
}

/** Also used inside the SAME native transaction that creates explicitly attributed delivery. */
internal fun SQLiteDatabase.settleTrackerWork(expected: TrackerWorkReview, reason: TrackerWorkReason): Boolean {
    require(reason in setOf(TrackerWorkReason.DISCARDED, TrackerWorkReason.TRANSFERRED))
    if (expected.reason in setOf(TrackerWorkReason.DISCARDED, TrackerWorkReason.TRANSFERRED)) return false
    val current = query("tracker_work_review", REVIEW_COLUMNS, "work_id=?", arrayOf(expected.receipt.workId), null, null, null).use {
        if (it.moveToFirst()) it.review() else null
    }
    if (current != expected) return false
    return update("tracker_work_review", ContentValues().apply {
        put("reason", reason.name); put("revision", expected.revision + 1)
    }, "work_id=? AND revision=?", arrayOf(expected.receipt.workId, expected.revision.toString())) > 0
}
