package com.anilili.data.extensions

import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Execution resources for the existing controller's native sessions, not another source/data store.
 * Factory siblings share one original-profile/package SDK scope and serialize calls. Retiring an
 * active call retires its package scope before another call can borrow its source instances.
 */
internal class MihonSourceSessions(private val preferences: NativeSourcePreferences, private val files: NativeExtensionFiles,
    private val loader: MihonPluginLoader, private val inspector: MihonArchiveInspector,
    private val verify: suspend (NativeInstalledPackage) -> Unit) {
    private val mutex = Mutex()
    private val groups = mutableMapOf<String, Group>()

    internal class Execution(val loaded: MihonPluginLoader.Loaded, val network: NativeSourceNetwork) {
        val id: String = UUID.randomUUID().toString()
        override fun toString() = "OwnedMihonExecution"
    }

    internal class Lease internal constructor(private val owner: MihonSourceSessions, internal val group: Group) {
        private val closed = AtomicBoolean(false)
        val current: Boolean get() = !closed.get() && !group.retired.get()
        suspend fun retain(): Lease = owner.retain(this)
        suspend fun <T> execute(before: suspend () -> Unit, action: suspend (Execution) -> T): T {
            check(current) { "Comics execution scope was retired" }
            before()
            return group.execute(before, action)
        }
        suspend fun close() { if (closed.compareAndSet(false, true)) owner.release(group) }
        override fun toString() = "OwnedMihonLease"
    }

    private suspend fun retain(original: Lease): Lease = mutex.withLock {
        val group = original.group
        check(original.current && groups[group.installed.source.packageKey] === group) { "Comics execution scope was retired" }
        group.references++; Lease(this, group)
    }

    suspend fun acquire(installed: NativeInstalledPackage): Lease {
        require(installed.source.engine == "mihon")
        while (true) {
            verify(installed); currentCoroutineContext().ensureActive()
            var acquired: Lease? = null
            val previous = mutex.withLock {
                val key = installed.source.packageKey
                val old = groups[key]
                if (old != null && !old.retired.get() && old.matches(installed)) {
                    old.references++; acquired = Lease(this, old); null
                } else if (old != null) old else {
                    require(groups.size < 32) { "Comics execution scope limit" }
                    val created = Group(installed, preferences, files, loader, inspector, verify)
                    created.references = 1; groups[key] = created; acquired = Lease(this, created); null
                }
            }
            acquired?.let { return it }
            val retiring = requireNotNull(previous)
            retiring.closeAndJoin()
            mutex.withLock { if (groups[retiring.installed.source.packageKey] === retiring) groups.remove(retiring.installed.source.packageKey) }
        }
    }

    private suspend fun release(group: Group) = withContext(NonCancellable) {
        val close = mutex.withLock {
            check(group.references > 0); group.references--
            (group.references == 0 || group.retired.get()).also { closing ->
                // A concurrent acquire must not borrow the last released scope before stop runs.
                if (closing) group.retired.set(true)
            }
        }
        if (close) {
            group.closeAndJoin()
            mutex.withLock { if (groups[group.installed.source.packageKey] === group) groups.remove(group.installed.source.packageKey) }
        }
    }

    internal class Group(val installed: NativeInstalledPackage, private val preferences: NativeSourcePreferences,
        private val files: NativeExtensionFiles, private val loader: MihonPluginLoader, private val inspector: MihonArchiveInspector,
        private val verify: suspend (NativeInstalledPackage) -> Unit) {
        var references = 0 // manager mutex only
        val retired = AtomicBoolean(false)
        private val stopping = AtomicBoolean(false)
        private val ready = AtomicBoolean(false)
        private val lock = Any()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val requests = Channel<Command<*>>(8, onUndeliveredElement = { it.fail(SourceWorkCancelled()) })
        private val finished = CompletableDeferred<Unit>()
        private var worker: Job? = null
        @Volatile private var context: NativeSourcePreferences.NativePreferenceContext? = null
        @Volatile private var active: Command<*>? = null
        @Volatile private var failure: Throwable? = null

        fun matches(other: NativeInstalledPackage): Boolean = installed.profileId == other.profileId
            && installed.source.packageKey == other.source.packageKey
            && installed.parent.lifecycle == other.parent.lifecycle
            && installed.installation.lifecycle == other.installation.lifecycle
            && installed.configurationRevision == other.configurationRevision
            && installed.parent.currentCode?.snapshotSha256 == other.parent.currentCode?.snapshotSha256

        suspend fun <T> execute(before: suspend () -> Unit, action: suspend (Execution) -> T): T {
            val command = Command(before, action)
            val cancel = command.reply.invokeOnCompletion {
                if (command.reply.isCancelled && !command.managedCompletion.get() && (!ready.get() || active === command)) stop()
            }
            try {
                start()
                requests.send(command)
                return command.reply.await()
            } finally {
                // Await cancellation must retire the actual SDK work, not leave a detached request.
                if (!command.reply.isCompleted) command.reply.cancel()
                cancel.dispose()
            }
        }

        private fun start() = synchronized(lock) {
            check(!retired.get()) { "Comics execution scope was retired" }
            if (worker == null) {
                val task = scope.launch(start = CoroutineStart.LAZY) { run() }
                worker = task
                task.invokeOnCompletion { error ->
                    retired.set(true)
                    val reason = failure ?: error ?: SourceWorkCancelled()
                    active?.fail(reason)
                    requests.close(reason)
                    while (true) (requests.tryReceive().getOrNull() ?: break).fail(reason)
                    finished.complete(Unit)
                    scope.cancel()
                }
                task.start()
            }
        }

        private suspend fun run() {
            var owner: NativeSourcePreferences.NativePreferenceContext? = null
            try {
                verify(installed); currentCoroutineContext().ensureActive()
                val opened = preferences.open(installed.profileId, installed.source.packageKey).also { owner = it }
                synchronized(lock) { check(!retired.get()); context = opened }
                opened.onClose(Closeable { stop() })
                check(opened.stamp().configurationRevision == installed.configurationRevision)
                val code = requireNotNull(installed.parent.currentCode)
                val archive = inspector.installed(files, requireNotNull(code.mihonArchive))
                // Comics image bodies share the existing staging ceiling; other native clients keep8MiB.
                NativeSourceNetwork(opened, maxBodyBytes = MAX_SOURCE_IMAGE_BYTES.toLong()).use { network ->
                    loader.withSources(archive, code.packageKey, opened, network, requireCurrent = {
                        check(!retired.get()); opened.requireCurrent(); verify(installed)
                    }) { loaded ->
                        val execution = Execution(loaded, network)
                        ready.set(true)
                        for (request in requests) {
                            if (!request.reply.isActive) continue
                            active = request
                            try {
                                verify(installed); opened.requireCurrent()
                                request.execute(execution)
                                verify(installed); opened.requireCurrent()
                            } catch (error: Throwable) { request.fail(error); throw error }
                            finally { active = null }
                        }
                    }
                }
            } catch (error: Throwable) { rememberFailure(error) }
            finally {
                context = null
                try { owner?.close() } catch (cleanup: Throwable) { rememberFailure(cleanup) }
            }
        }

        private fun stop() {
            retired.set(true)
            if (!stopping.compareAndSet(false, true)) return
            requests.close(SourceWorkCancelled())
            try { context?.close() } catch (cleanup: Throwable) { rememberFailure(cleanup) }
            // Close private sockets before joining even when source code is in blocking execute().
            scope.cancel()
            synchronized(lock) { if (worker == null) finished.complete(Unit) }
        }

        suspend fun closeAndJoin() = withContext(NonCancellable + Dispatchers.IO) {
            stop(); finished.await()
        }

        private fun rememberFailure(error: Throwable) = synchronized(lock) {
            val previous = failure
            if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
        }

        private class Command<T>(private val before: suspend () -> Unit, private val action: suspend (Execution) -> T) {
            val reply = CompletableDeferred<T>()
            val managedCompletion = AtomicBoolean(false)
            fun fail(error: Throwable) { managedCompletion.set(true); reply.completeExceptionally(error) }
            suspend fun execute(execution: Execution) = supervisorScope {
                if (!reply.isActive) return@supervisorScope
                val operation = async {
                    before(); currentCoroutineContext().ensureActive()
                    val result = action(execution)
                    before(); currentCoroutineContext().ensureActive()
                    result
                }
                val cancel = reply.invokeOnCompletion { if (reply.isCancelled) operation.cancel() }
                try {
                    val result = operation.await()
                    managedCompletion.set(true); reply.complete(result)
                } catch (error: Throwable) { fail(error) }
                finally { cancel.dispose() }
            }
        }
    }
}
