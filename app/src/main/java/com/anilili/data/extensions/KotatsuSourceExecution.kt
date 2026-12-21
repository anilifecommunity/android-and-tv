package com.anilili.data.extensions

import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koitharu.kotatsu.parsers.MangaParser

/** One original parser/private context, retained by its actual catalogue and image consumers. */
internal class KotatsuSourceExecution(private val owner: NativeSourcePreferences.NativePreferenceContext,
    val context: KotatsuLoaderContext, val parser: MangaParser, private val verify: suspend () -> Unit) : Closeable {
    val generation: String = UUID.randomUUID().toString()
    private val lock = Any()
    private val serial = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finished = CompletableDeferred<Unit>()
    private val work = mutableSetOf<Job>()
    private var references = 0
    private var retired = false
    init { owner.onClose(this) }

    fun acquire(): Lease = synchronized(lock) {
        check(!retired); context.requireCurrent(); references++; Lease()
    }

    internal inner class Lease internal constructor() : Closeable {
        private var closed = false // execution lock
        private val jobs = mutableSetOf<Job>()
        private val released = CompletableDeferred<Pair<List<Job>, Boolean>>()
        val generation get() = this@KotatsuSourceExecution.generation
        val current get() = synchronized(lock) { !closed && !retired && runCatching { context.requireCurrent() }.isSuccess }

        fun retain(): Lease = synchronized(lock) { check(!closed && !retired); acquire() }
        suspend fun validate() {
            check(current) { "Comics execution scope was retired" }
            verify(); context.requireCurrent(); currentCoroutineContext().ensureActive(); check(current)
        }

        suspend fun <T> execute(action: suspend (KotatsuSourceExecution) -> T): T = withContext(Dispatchers.IO) {
            coroutineScope {
                val job = currentCoroutineContext().job
                synchronized(lock) { check(!closed && !retired); check(jobs.add(job)); work.add(job) }
                try { serial.withLock {
                    validate()
                    action(this@KotatsuSourceExecution).also { validate() }
                } } finally { synchronized(lock) { jobs.remove(job); work.remove(job) } }
            }
        }

        override fun close() {
            val release = synchronized(lock) {
                if (closed) return
                closed = true; check(references > 0); references--
                jobs.toList() to (references == 0 || retired)
            }
            try {
                release.first.forEach { it.cancel(SourceWorkCancelled()) }
                if (release.second) this@KotatsuSourceExecution.close()
            } finally { released.complete(release) }
        }

        suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
            close()
            val release = released.await()
            release.first.joinAll()
            if (release.second) finished.await()
        }
        override fun toString() = "OwnedKotatsuLease"
    }

    override fun close() {
        val active = synchronized(lock) {
            if (retired) return
            retired = true; work.toList()
        }
        // Abort actual sockets/scripts before joining SDK work, including blocking execute().
        var failure: Throwable? = null
        try { context.close() } catch (error: Throwable) { failure = error }
        active.forEach { it.cancel(SourceWorkCancelled()) }
        scope.launch {
            try {
                active.joinAll()
                try { context.closeAndJoin() } finally { owner.release(this@KotatsuSourceExecution); owner.close() }
                failure?.let { throw it }
                finished.complete(Unit)
            } catch (error: Throwable) { finished.completeExceptionally(error) }
            finally { scope.cancel() }
        }
    }
    override fun toString() = "OwnedKotatsuExecution"
}
