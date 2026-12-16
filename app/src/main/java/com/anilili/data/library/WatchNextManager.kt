package com.anilili.data.library

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.anilili.data.AppGraph
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.nav.Routes
import com.anilili.data.profiles.Profiles
import java.util.concurrent.ConcurrentHashMap

/**
 * Publishes the user's in-progress episode to the Android TV launcher's "Continue Watching"
 * (Watch Next) row — the TV-native counterpart of notifications. Selecting the card deep-links
 * straight back into the watch screen at the saved position.
 *
 * Only real Android TV / Google TV launchers read this provider; on phones this is skipped and
 * on Fire TV (which has no TvProvider) every call fails harmlessly inside runCatching.
 */
object WatchNextManager {
    private const val PREFS = "anilili_watch_next"
    private const val PUBLISH_THROTTLE_MS = 60_000L

    /** Progress saves arrive every few seconds during playback; the launcher doesn't need that. */
    private val lastPublished = ConcurrentHashMap<String, Long>()

    /** Caller captures origin before queueing; the lifecycle gate covers the final OS effects. */
    internal suspend fun reconcile(context: Context, profile: String, entries: List<HistoryEntry>, removed: Collection<Int>,
        clearMissing: Boolean, validate: suspend () -> Unit) = Profiles.withActiveProfile(profile) {
        validate()
        entries.filter { LibraryStore.historyFor(it.anilistId) == it }.forEach { publish(context, it, profile) }
        removed.filter { LibraryStore.historyFor(it) == null }.forEach { remove(context, it) }
        if (clearMissing) {
            val present = LibraryStore.history.value.map { it.anilistId }.toSet()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.keys.mapNotNull(String::toIntOrNull)
                .filterNot { it in present }.forEach { remove(context, it) }
        }
    }

    @SuppressLint("RestrictedApi") // tvprovider exposes these builder methods for launcher clients.
    private fun publish(context: Context, entry: HistoryEntry, profile: String) {
        if (com.anilili.data.privacy.IncognitoMode.on) return
        if (Build.VERSION.SDK_INT < 26 || !AppGraph.isTv) return
        val now = System.currentTimeMillis()
        val throttleKey = "$profile:${entry.anilistId}"
        val last = lastPublished[throttleKey] ?: 0L
        if (now - last < PUBLISH_THROTTLE_MS) return

        runCatching {
            val app = context.applicationContext
            val watchIntent = Intent(app, com.anilili.MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(
                    Routes.EXTRA_ROUTE,
                    Routes.watch(entry.anilistId, entry.provider, entry.category, entry.episodeLabel),
                )
                putExtra(Routes.EXTRA_PROFILE, profile)
            }
            val program = WatchNextProgram.Builder()
                .setType(TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(now)
                .setTitle(entry.title)
                .setEpisodeTitle(entry.episodeTitle ?: "Episode ${entry.episodeLabel}")
                .setEpisodeNumber(entry.episodeNumber.toInt())
                .setInternalProviderId(entry.anilistId.toString())
                .setIntentUri(Uri.parse(watchIntent.toUri(Intent.URI_INTENT_SCHEME)))
                .apply {
                    entry.cover?.let { setPosterArtUri(Uri.parse(it)) }
                    if (entry.durationMs > 0) {
                        setDurationMillis(entry.durationMs.toInt())
                        setLastPlaybackPositionMillis(entry.positionMs.coerceAtLeast(0).toInt())
                    }
                }
                .build()

            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existingId = prefs.getLong(entry.anilistId.toString(), -1L)
            if (existingId > 0) {
                val updated = app.contentResolver.update(
                    TvContractCompat.buildWatchNextProgramUri(existingId),
                    program.toContentValues(),
                    null,
                    null,
                )
                if (updated > 0) { lastPublished[throttleKey] = now; return }
            }
            val uri = app.contentResolver.insert(
                TvContractCompat.WatchNextPrograms.CONTENT_URI,
                program.toContentValues(),
            )
            uri?.lastPathSegment?.toLongOrNull()?.let { id ->
                if (!prefs.edit().putLong(entry.anilistId.toString(), id).commit()) {
                    app.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(id), null, null)
                    return
                }
                lastPublished[throttleKey] = now
                DiagnosticsLog.event("WatchNext published id=${entry.anilistId} programId=$id")
            }
        }.onFailure {
            // No TvProvider on this device (Fire TV) or the launcher rejected it: nothing to do.
        }
    }

    private fun remove(context: Context, anilistId: Int) {
        if (Build.VERSION.SDK_INT < 26 || !AppGraph.isTv) return
        runCatching {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existingId = prefs.getLong(anilistId.toString(), -1L)
            if (existingId > 0) {
                app.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(existingId), null, null)
                prefs.edit().remove(anilistId.toString()).commit()
            }
            lastPublished.keys.removeAll { it.endsWith(":$anilistId") }
        }
    }

    fun removeAll(context: Context) {
        if (Build.VERSION.SDK_INT < 26 || !AppGraph.isTv) return
        runCatching {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.all.keys.toList().forEach { key ->
                val id = prefs.getLong(key, -1L)
                if (id > 0) {
                    app.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(id), null, null)
                }
            }
            prefs.edit().clear().apply()
            lastPublished.clear()
        }
    }
}
