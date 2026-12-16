package com.anilili.data.auth

import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.StaleAccountScopeException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/** Device login authority, never a provider credential or a portable account identifier. */
internal class SimklSession(val profile: String, val key: String, private val generation: Long) {
    fun requireCurrent() {
        if (profile != Profiles.storageProfileId || this != SimklAuthManager.session()) throw StaleAccountScopeException()
    }
    override fun equals(other: Any?) = other is SimklSession && profile == other.profile && key == other.key && generation == other.generation
    override fun hashCode() = 31 * (31 * profile.hashCode() + key.hashCode()) + generation.hashCode()
    override fun toString() = "SimklSession"
}

internal class SimklRequestContext(val session: SimklSession, private val verifyOrigin: () -> Unit = {}) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SimklRequestContext>
    fun requireCurrent() { session.requireCurrent(); verifyOrigin() }
}

internal suspend fun <T> withSimklSession(session: SimklSession, verifyOrigin: () -> Unit = {}, action: suspend () -> T): T {
    val authority = SimklRequestContext(session, verifyOrigin)
    authority.requireCurrent()
    return withContext(authority) {
        val result = action()
        authority.requireCurrent()
        result
    }
}
