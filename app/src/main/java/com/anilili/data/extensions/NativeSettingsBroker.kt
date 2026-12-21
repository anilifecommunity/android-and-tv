package com.anilili.data.extensions

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Caller freezes/captures existing source playback and drains package work before returning this. */
internal fun interface NativeSettingsAdmission { suspend fun release() }

internal class NativeSettingsVisit internal constructor(val intent: Intent, val installed: NativeInstalledPackage,
    private val revoke: () -> Unit, private val done: Deferred<Unit>) : Closeable {
    override fun close() = revoke()
    suspend fun awaitClosed() = done.await()
    override fun toString() = "NativeSettingsVisit"
}

/** Owns the existing encrypted preferences and exact-code grant while one private UI process lives.
 * No execution grant, profile state or private value is reconstructed from a runtime receipt.
 */
internal class NativeSettingsBroker(private val context: Context, private val packages: NativePackageStore,
    private val preferences: NativeSourcePreferences, private val files: NativeExtensionFiles,
    private val changes: Flow<*>, private val scope: CoroutineScope,
    private val quiesce: suspend (NativeInstalledPackage) -> NativeSettingsAdmission,
    private val processPresent: () -> Boolean? = { nativeSettingsProcessPresent(context) },
    private val terminate: () -> Unit = { terminateNativeSettingsProcess(context) },
    private val graceMillis: Long = 5000) {
    init { require(graceMillis in 1..30_000) }
    private val admission = Mutex()
    private var current: NativeSettingsVisit? = null

    suspend fun removeInactiveBrowserData(profile: String, activeProfile: () -> String) = admission.withLock {
        fun requireInactive() { check(profile != activeProfile()) { "Switch away before removing this profile" } }
        requireInactive()
        val owners = packages.historicalPackages(profile)
        val browserRecords = packages.browserProfiles.records(profile)
        if (owners.isEmpty() && browserRecords.isEmpty()) return@withLock
        check(current == null && processPresent() == false) { "Close native source settings before removing a profile" }
        if (browserRecords.isNotEmpty()) withContext(Dispatchers.Main.immediate) {
            packages.browserProfiles.removeInactive(profile, ::requireInactive) {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE))
                    nativeBrowserProfileAccess(androidx.webkit.ProfileStore.getInstance()) else null
            }
        }
        withContext(Dispatchers.IO) {
            owners.forEach { key -> NativeSettingsBrowserFiles.remove(context, nativeSettingsBrowserDomain(profile, key), ::requireInactive) }
        }
        requireInactive()
        check(processPresent() == false) { "Native settings process inventory changed during cleanup" }
    }

    /** Only authoritative absence permits retiring references left by an old main process. */
    suspend fun recoverDeadReferences(): Int = admission.withLock {
        check(current == null) { "Native source settings are still open" }
        check(processPresent() == false) { "Close the previous source settings screen before retrying" }
        val stale = packages.runtimeLeases().filter { it.host.endsWith(":settings") }
        stale.count { packages.releaseRuntimeReference(it) }
    }

    suspend fun open(profile: String, ownerKey: String): NativeSettingsVisit = admission.withLock {
        scope.coroutineContext.ensureActive()
        check(current == null && processPresent() == false) { "Close the previous source settings screen before retrying" }
        packages.runtimeLeases().filter { it.host.endsWith(":settings") }.forEach { packages.releaseRuntimeReference(it) }
        val installed = packages.load(profile, ownerKey)
        require("settings" in installed.source.capabilities)
        val paused = quiesce(installed)
        var handle: NativeRuntimeHandle? = null
        var owner: NativeSourcePreferences.NativePreferenceContext? = null
        var server: NativeSettingsBinder? = null
        var prepared: NativeSettingsVisit? = null
        try {
            packages.withSettings(installed) { Unit }
            packages.recoverSettings(profile, installed.source.packageKey)
            val launch = NativeSettingsLaunch(requireNotNull(installed.parent.currentCode), installed.source,
                nativeSettingsBrowserDomain(profile, installed.source.packageKey),
                mihonCacheNamespace = if (installed.source.engine == "mihon") nativeMihonCacheNamespace(profile, installed.source.packageKey) else null)
            val retained = packages.pinRuntime(installed, files, launch.host, launch.abi, UUID.randomUUID().toString()).also { handle = it }
            val privateOwner = preferences.open(profile, launch.code.packageKey, NativePreferencePurpose.USER_SETTINGS).also { owner = it }
            val endpoint = NativeSettingsCheckedRpc(packages, installed, NativeSettingsPreferencesEndpoint(privateOwner) {})
            val drained = CompletableDeferred<Unit>()
            val dead = CompletableDeferred<Unit>()
            val attached = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<Unit>()
            val peerLock = Any()
            var peer: IBinder? = null
            val death = IBinder.DeathRecipient { dead.complete(Unit) }
            val capability = NativeSettingsBinder(endpoint, launch.encode(), retired = { drained.complete(Unit) }, attached = { token, _ ->
                synchronized(peerLock) {
                    peer = token
                    // A separate watch survives CLOSE acknowledgement; the parent pin does too.
                    try { token.linkToDeath(death, 0) } catch (_: Exception) { dead.complete(Unit) }
                    attached.complete(Unit)
                }
            }).also { server = it }
            privateOwner.onClose(Closeable { try { capability.close() } finally { revoked.complete(Unit) } })
            privateOwner.requireCurrent()
            val completion = CompletableDeferred<Unit>()
            val intent = Intent(context, NativeSettingsActivity::class.java).putExtras(Bundle().apply {
                putBinder(NativeSettingsActivity.EXTRA_CAPABILITY, capability)
            })
            val visit = NativeSettingsVisit(intent, installed, capability::close, completion).also { prepared = it; current = it }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var failure: Throwable? = null
                val watcher = launch {
                    changes.collect {
                        try { packages.withSettings(installed) { privateOwner.requireCurrent() } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { capability.close() }
                    }
                }
                val abandoned = launch { delay(30_000); if (!attached.isCompleted) capability.close() }
                val unresponsive = launch {
                    revoked.await(); delay(graceMillis)
                    // Approved native unload code may ignore coroutine cancellation. Kill only the
                    // app's exact private settings process, then still wait for confirmed absence.
                    if (attached.isCompleted && processPresent() != false) try { terminate() } catch (_: Exception) { }
                }
                try {
                    drained.await()
                    if (attached.isCompleted) {
                        // Even after a Binder death, unknown process inventory must retain code.
                        while (processPresent() != false) {
                            if (dead.isCompleted) delay(250) else withTimeoutOrNull(250) { dead.await() }
                        }
                    }
                } catch (error: Throwable) { failure = error }
                finally { withContext(NonCancellable) {
                    watcher.cancelAndJoin(); abandoned.cancelAndJoin(); unresponsive.cancelAndJoin()
                    val token = synchronized(peerLock) { peer }
                    if (token != null) try { token.unlinkToDeath(death, 0) } catch (_: Exception) { }
                    try {
                        capability.close()
                        // Cancellation/unknown liveness preserves the durable reference.
                        if (failure == null) retained.closeAndJoin()
                    } catch (error: Throwable) { failure = error }
                    finally {
                        try { paused.release() } catch (error: Throwable) { failure = error }
                        admission.withLock { if (current === visit) current = null }
                        if (failure == null) completion.complete(Unit) else completion.completeExceptionally(requireNotNull(failure))
                    }
                } }
            }
            currentCoroutineContext().ensureActive()
            visit
        } catch (failure: Throwable) {
            val visit = prepared
            if (visit != null) visit.close() else withContext(NonCancellable) {
                try { try { server?.close() } finally { owner?.close() } }
                catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                try { handle?.closeAndJoin() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                try { paused.release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }
}

private fun terminateNativeSettingsProcess(context: Context) {
    val processes = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
        ?: throw NativeSettingsUnavailable()
    check(processes.any { it.uid == Process.myUid() && it.pid == Process.myPid() }) { "Native process inventory unavailable" }
    processes.filter { it.uid == Process.myUid() && it.pid != Process.myPid()
        && it.processName == "${context.packageName}:native_settings" }.forEach { Process.killProcess(it.pid) }
}

private fun nativeSettingsProcessPresent(context: Context): Boolean? {
    val processes = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses ?: return null
    // Empty or incomplete inventory is not proof that the other app process has exited.
    if (processes.none { it.uid == Process.myUid() && it.pid == Process.myPid() }) return null
    return processes.any { it.uid == Process.myUid() && it.processName == "${context.packageName}:native_settings" }
}
