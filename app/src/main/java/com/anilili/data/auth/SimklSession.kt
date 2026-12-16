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

internal class SimklRequestContext(val session: SimklSession) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SimklRequestContext>
}

internal suspend fun <T> withSimklSession(session: SimklSession, action: suspend () -> T): T {
    session.requireCurrent()
    return withContext(SimklRequestContext(session)) {
        val result = action()
        session.requireCurrent()
        result
    }
}
