package com.anilili.playback

import com.anilili.data.extensions.*
import kotlinx.coroutines.*

/** One bounded resolver under the existing process playback scope. No screen/Activity callbacks. */
internal class SourceVideoResolver(private val scope: CoroutineScope, private val stamp: () -> Pair<String?, Long>,
    private val playable: (SourceVideoResult) -> Boolean) {
    private val lock = Any()
    private class Ticket(val owner: String, val route: String, val unit: SourceMediaUnit, val stamp: Pair<String?, Long>) {
        val first = CompletableDeferred<SourceVideoResult>()
        @Volatile var result: SourceVideoResult? = null
        lateinit var job: Job
    }
    private var active: Ticket? = null

    suspend fun resolve(owner: String, route: String, unit: SourceMediaUnit, expectedStamp: Pair<String?, Long>,
        produce: suspend (suspend (SourceVideoResult) -> Unit) -> Unit): SourceVideoResult {
        check(stamp() == expectedStamp)
        val ticket = Ticket(owner, route, unit, expectedStamp)
        val previous = synchronized(lock) {
            ticket.job = scope.launch(start = CoroutineStart.LAZY) { run(ticket, produce) }
            ticket.job.invokeOnCompletion { failure -> if (failure != null) ticket.first.completeExceptionally(failure) }
            active.also { active = ticket }
        }
        previous?.job?.cancel(SourceWorkCancelled())
        ticket.job.start()
        try { return ticket.first.await() }
        catch (failure: Throwable) { cancel(ticket); throw failure }
    }

    private suspend fun run(ticket: Ticket, produce: suspend (suspend (SourceVideoResult) -> Unit) -> Unit) {
        try {
            withTimeout(60_000) { coroutineScope {
                val monitor = launch {
                    while (isActive) {
                        delay(250)
                        if (stamp() != ticket.stamp) this@coroutineScope.cancel(SourceWorkCancelled())
                    }
                }
                try { produce { result ->
                    currentCoroutineContext().ensureActive()
                    val aggregate = synchronized(lock) {
                        check(active === ticket && stamp() == ticket.stamp)
                        require(result.authority.profileId == ticket.unit.profileId && result.authority.installation.ownerKey == ticket.owner
                            && result.authority.configurationSha256 == ticket.unit.configurationSha256)
                        val before = ticket.result
                        if (before == null) result.also { ticket.result = it; it.resolution(SourceResolutionStatus.RESOLVING) }
                        else before.also { it.update(result) }
                    }
                    if (playable(aggregate)) ticket.first.complete(aggregate)
                } } finally { monitor.cancelAndJoin() }
            } }
            ticket.result?.resolution(SourceResolutionStatus.COMPLETE)
            if (!ticket.first.isCompleted) ticket.first.completeExceptionally(IllegalStateException("Source returned no supported video"))
        } catch (_: TimeoutCancellationException) {
            ticket.result?.resolution(SourceResolutionStatus.PARTIAL_FAILURE)
            ticket.first.completeExceptionally(IllegalStateException("Source video resolution timed out"))
        } catch (cancelled: CancellationException) {
            ticket.result?.resolution(SourceResolutionStatus.CANCELLED)
            ticket.first.completeExceptionally(cancelled)
        } catch (_: Exception) {
            ticket.result?.resolution(SourceResolutionStatus.PARTIAL_FAILURE)
            ticket.first.completeExceptionally(IllegalStateException("Source video resolution failed"))
        }
    }

    private fun cancel(ticket: Ticket) {
        val retired = synchronized(lock) { if (active === ticket) active.also { active = null } else null }
        retired?.job?.cancel(SourceWorkCancelled())
    }
    fun cancel(owner: String, route: String) {
        val retired = synchronized(lock) { active?.takeIf { it.owner == owner && it.route == route }?.also { active = null } }
        retired?.job?.cancel(SourceWorkCancelled())
    }
    fun cancelResult(result: SourceVideoResult) {
        val retired = synchronized(lock) { active?.takeIf { it.result === result }?.also { active = null } }
        retired?.job?.cancel(SourceWorkCancelled())
    }
}
