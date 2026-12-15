package com.anilili.data.extensions

import android.content.Context
import androidx.work.*
import com.anilili.data.AppGraph
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.playback.PlaybackStatus
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Cancel rather than compete with playback or foreground source/package work. */
internal suspend fun sourceBackgroundWindow(busy: Flow<Boolean>, operation: suspend () -> Unit): Boolean = coroutineScope {
    if (busy.first()) return@coroutineScope false
    var yielded = false
    val task = async(start = CoroutineStart.LAZY) { operation() }
    val monitor = launch(start = CoroutineStart.UNDISPATCHED) {
        busy.collect { if (it) { yielded = true; task.cancel() } }
    }
    try { task.await(); !yielded }
    catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); if (yielded) false else throw cancelled }
    finally { monitor.cancelAndJoin() }
}

/** Installed selected origins only; refresh and manual install retain all trust and rollback checks. */
internal class SourceAutoUpdater(private val registry: ExtensionRepositoryRegistry, private val installer: SourcePackageInstaller) {
    suspend fun run(startAfter: String? = null, visited: (String) -> Unit = {}): Int {
        val active = registry.repositories().map { it.trust.baseUrl }.toSet()
        val installed = registry.installedSources().filter { it.baseUrl in active }.sortedBy { it.ownerKey }
        val offset = installed.indexOfFirst { it.ownerKey == startAfter }.let { if (it < 0) 0 else it + 1 }
        val feeds = mutableMapOf<String, CachedExtensionRepository?>()
        var updated = 0
        for (before in installed.drop(offset) + installed.take(offset)) {
            currentCoroutineContext().ensureActive()
            try {
                if (!feeds.containsKey(before.baseUrl)) feeds[before.baseUrl] = try { registry.refresh(before.baseUrl) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                val source = feeds[before.baseUrl]?.feed?.packages?.firstOrNull { it.identity == before.identity } ?: continue
                // A manual rollback retains the rejected package as the previous snapshot.
                if (source.versionCode <= before.versionCode || source.entrySha256 == before.entrySha256
                    || source.entrySha256 == before.previousEntrySha256) continue
                try {
                    if (registry.installationFor(before.baseUrl, before.identity) != before) continue
                    installer.install(before.baseUrl, before.identity, source.entrySha256, background = true, expectedInstallationLifecycle = before.lifecycle)
                    updated++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A failed source cannot erase the working package or stop unrelated updates. */ }
            } finally {
                // Resume after the last attempted owner even when a pass yields or reaches its time limit.
                withContext(NonCancellable + Dispatchers.IO) { visited(before.ownerKey) }
            }
        }
        return updated
    }
}

class SourceUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.readyForBackgroundWork(applicationContext)) return Result.retry()
        SettingsStore.awaitLoaded()
        if (!SettingsStore.extensionAutoUpdates.value) return Result.success()
        val profile = Profiles.activeId.value
        val foreground = combine(AppGraph.sourceSessions.foregroundBusy, SourceForegroundStatus.windows) { calls, windows -> calls || windows > 0 }
        val busy = combine(PlaybackStatus.isPlaying, foreground,
            AppGraph.sourceInstaller.foregroundBusy, SettingsStore.extensionAutoUpdates, Profiles.activeId) { playing, reading, installing, enabled, active ->
            playing || reading || installing || !enabled || active != profile
        }
        return try {
            val cursor = applicationContext.getSharedPreferences("source-update-schedule", Context.MODE_PRIVATE)
            val completed = sourceBackgroundWindow(busy) {
                withTimeout(120_000) { SourceAutoUpdater(AppGraph.sourceRegistry, AppGraph.sourceInstaller)
                    .run(cursor.getString("last-owner", null)) { owner -> check(cursor.edit().putString("last-owner", owner).commit()) } }
            }
            if (completed) Result.success() else Result.retry()
        } catch (_: TimeoutCancellationException) { Result.retry() }
        catch (_: SourceWorkCancelled) { currentCoroutineContext().ensureActive(); Result.retry() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Result.retry() }
    }
}

internal object SourceUpdateScheduler {
    private const val NAME = "source-package-updates"
    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<SourceUpdateWorker>(12, TimeUnit.HOURS)
            .setInitialDelay(30, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
