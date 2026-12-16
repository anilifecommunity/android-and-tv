package com.anilili.data.auth

import com.anilili.data.storage.StaleAccountScopeException
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/** Opaque device-login identity. Neither credentials nor this identifier belong in diagnostics. */
internal class TrackerSession(val service: AccountService, internal val key: String, private val generation: Long) {
    fun requireCurrent() {
        if (this != AccountService.captureSession(service)) throw StaleAccountScopeException()
    }
    override fun equals(other: Any?) = other is TrackerSession && service == other.service && key == other.key && generation == other.generation
    override fun hashCode() = 31 * (31 * service.hashCode() + key.hashCode()) + generation.hashCode()
    override fun toString() = "TrackerSession"
}

internal fun trackerSessionKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** Carried through existing repository calls, including their metadata lookups and retries. */
internal class TrackerRequestContext(val session: TrackerSession?, private val admission: () -> Unit = {}) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TrackerRequestContext>
    fun requireCurrent() {
        if (session != null) session.requireCurrent()
        else if (AccountService.captureSession() != null) throw StaleAccountScopeException()
        admission()
    }
}

internal suspend fun <T> withTrackerSession(session: TrackerSession?, admission: () -> Unit = {}, action: suspend () -> T): T {
    val context = TrackerRequestContext(session, admission)
    context.requireCurrent()
    return withContext(context) {
        val result = action()
        context.requireCurrent()
        result
    }
}
