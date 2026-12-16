package com.anilili.data.reminder

import android.content.Context
import android.app.Notification
import android.app.NotificationManager
import android.content.SharedPreferences
import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.validateLocalId
import com.anilili.diagnostics.DiagnosticsLog
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * One notification per aired episode, whichever path noticed it first.
 *
 * Three things can announce the same episode — the local release alarm, the AniList feed poll and
 * the bell's "airs soon" reminder — and they used to post under three unrelated ids in three
 * channels, so a single episode could leave two or three rows in the shade. Two ways it happened in
 * practice: a logged-in user's local alarm stayed armed whenever the AniList list lookup failed
 * (the filter that is meant to hand those shows to AniList fell back to "none"), and an alarm that
 * cold-started the process was re-armed by `AutomaticReleaseManager.init` a second before its own
 * receiver removed it, so it fired twice.
 *
 * Every path uses the original profile and a title/episode tag, so equal integer IDs cannot
 * collide. Announcement claims follow the native post; failed effects remain retryable with
 * the same tag/id and replacements alert only once. Exact posted receipts own cancellation.
 */
object EpisodeAlertLedger {
    /** Historical unowned tag, retained for upgrade accounting; new posts use scoped tags. */
    const val TAG = "episode"

    private const val PREFS = "anilili_episode_alerts"
    private const val KEY = "announced"
    private const val KEEP_SECONDS = 21L * 24 * 60 * 60
    private const val MAX_ENTRIES = 500

    private val lock = Any()
    private const val KEY_POSTED = "posted"
    private val json = Json { ignoreUnknownKeys = true }
    @Serializable private data class Posted(val tag: String, val id: Int, val group: String)

    private fun owner(profile: String): String { validateLocalId(profile); return trackerSessionKey(profile) }
    internal fun tag(profile: String, kind: String): String = "anilife-alert:${owner(profile)}:$kind"
    private fun prefs(context: Context, profile: String): SharedPreferences =
        context.applicationContext.getSharedPreferences("${PREFS}_${owner(profile)}", Context.MODE_PRIVATE)

    private fun restoreString(prefs: SharedPreferences, key: String, previous: String?) {
        prefs.edit().apply { if (previous == null) remove(key) else putString(key, previous) }.commit()
    }
    private fun persist(prefs: SharedPreferences, key: String, value: String) {
        val previous = prefs.getString(key, null)
        if (!prefs.edit().putString(key, value).commit()) {
            restoreString(prefs, key, previous)
            throw IOException("Notification ownership could not be saved")
        }
    }
    private fun posted(prefs: SharedPreferences, profile: String): List<Posted> =
        prefs.getString(KEY_POSTED, null)?.let { raw ->
            json.decodeFromString(ListSerializer(Posted.serializer()), raw).also { rows ->
                require(rows.size <= MAX_ENTRIES && rows.all { it.tag.startsWith(tag(profile, "")) && it.group in GROUPS })
            }
        }.orEmpty()

    private val GROUPS = setOf(AniListNotificationPushManager.CHANNEL_ID, AutomaticReleaseManager.CHANNEL_ID, ReminderManager.CHANNEL_ID)

    /** Remember the exact native tag/id before posting, so API22 cleanup never needs cancelAll. */
    private fun post(context: Context, profile: String, tag: String, id: Int, notification: Notification) {
        check(Profiles.storageProfileId == profile) { "Notification profile changed" }
        val group = requireNotNull(notification.group).also { require(it in GROUPS) }
        val prefs = prefs(context, profile)
        val receipt = Posted(tag, id, group)
        val all = posted(prefs, profile).filterNot { it.tag == tag && it.id == id } + receipt
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        all.dropLast(MAX_ENTRIES).forEach { manager.cancel(it.tag, it.id) }
        val rows = all.takeLast(MAX_ENTRIES)
        persist(prefs, KEY_POSTED, json.encodeToString(ListSerializer(Posted.serializer()), rows))
        // A failed native effect leaves a harmless owned receipt and no announcement claim. The
        // existing worker/feed can retry the same tag/id; successful replacements alert only once.
        manager.notify(tag, id, notification)
    }

    fun postEpisode(context: Context, profile: String, mediaId: Int, episode: Int, source: String,
        announced: Boolean, notification: Notification): Boolean = synchronized(lock) {
        require(mediaId > 0 && episode > 0)
        val prefs = prefs(context, profile)
        val now = System.currentTimeMillis() / 1000L
        val entries = prune(decode(prefs.getString(KEY, null)), now)
        val key = key(mediaId, episode)
        if (key in entries) {
            DiagnosticsLog.event("episode_alert", "duplicate.skipped", mapOf("mediaId" to mediaId, "episode" to episode, "source" to source))
            return@synchronized false
        }
        post(context, profile, tag(profile, "episode:$mediaId:$episode"), notificationId(mediaId, episode), notification)
        if (announced) persist(prefs, KEY, encode(prune(entries + (key to now), now)))
        true
    }

    fun postAccount(context: Context, profile: String, id: Int, notification: Notification) = synchronized(lock) {
        post(context, profile, tag(profile, "account"), id, notification)
    }

    fun postSummary(context: Context, profile: String, kind: String, id: Int, notification: Notification) = synchronized(lock) {
        require(kind in setOf("account", "release"))
        post(context, profile, tag(profile, "$kind-summary"), id, notification)
    }

    /** Explicit profile/group inventory; unowned legacy notifications and foreground services stay untouched. */
    fun dismiss(context: Context, profile: String, group: String? = null) = synchronized(lock) {
        require(group == null || group in GROUPS)
        val prefs = prefs(context, profile)
        val rows = posted(prefs, profile)
        val selected = rows.filter { group == null || it.group == group }
        if (selected.isEmpty()) return@synchronized
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        selected.forEach { manager.cancel(it.tag, it.id) }
        persist(prefs, KEY_POSTED, json.encodeToString(ListSerializer(Posted.serializer()), rows - selected.toSet()))
    }

    fun deleteProfile(context: Context, profile: String) {
        dismiss(context, profile)
        if (!prefs(context, profile).edit().clear().commit()) throw IOException("Profile notification history could not be removed")
    }

    fun notificationId(mediaId: Int, episode: Int): Int = 31 * mediaId + episode

    /**
     * True for the first caller for this episode, false for every later one. Committed
     * synchronously: the AniList poll can run as the periodic and the immediate job at once.
     */
    fun claim(context: Context, profile: String, mediaId: Int, episode: Int, source: String): Boolean {
        if (mediaId <= 0 || episode <= 0) return true
        val prefs = prefs(context, profile)
        val now = System.currentTimeMillis() / 1000L
        val key = key(mediaId, episode)
        synchronized(lock) {
            val entries = prune(decode(prefs.getString(KEY, null)), now)
            if (key in entries) {
                DiagnosticsLog.event(
                    "episode_alert",
                    "duplicate.skipped",
                    mapOf("mediaId" to mediaId, "episode" to episode, "source" to source),
                )
                return false
            }
            persist(prefs, KEY, encode(prune(entries + (key to now), now)))
        }
        return true
    }

    internal fun key(mediaId: Int, episode: Int) = "$mediaId:$episode"

    internal fun prune(entries: Map<String, Long>, nowSeconds: Long): Map<String, Long> =
        entries.filterValues { nowSeconds - it < KEEP_SECONDS }
            .entries
            .sortedByDescending { it.value }
            .take(MAX_ENTRIES)
            .associate { it.key to it.value }

    internal fun encode(entries: Map<String, Long>): String =
        entries.entries.joinToString(",") { "${it.key}=${it.value}" }

    internal fun decode(raw: String?): Map<String, Long> =
        raw.orEmpty().split(',').mapNotNull { part ->
            val (key, at) = part.split('=').takeIf { it.size == 2 } ?: return@mapNotNull null
            at.toLongOrNull()?.let { key to it }
        }.toMap()
}
