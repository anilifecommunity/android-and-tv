package com.anilili.data.remote

import com.anilili.data.auth.SimklAuthManager
import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.auth.SimklSession
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.StaleAccountScopeException
import com.anilili.data.storage.TRACKER_KEY_PATTERN
import com.anilili.data.storage.validateLocalId

/** Persistable opaque ownership, not a provider grant or proof of the remote person's identity. */
internal data class SimklWorkOrigin(val profile: String, val scopeKey: String, val loginKey: String) {
    init { validateLocalId(profile); require(TRACKER_KEY_PATTERN.matches(scopeKey)); require(TRACKER_KEY_PATTERN.matches(loginKey)) }
    fun requireCurrent() { if (this != capture()) throw StaleAccountScopeException() }
    override fun toString() = "SimklWorkOrigin"
    companion object {
        private fun scopeKey(account: AccountScope) = trackerSessionKey(account.binding?.scope ?: "guest")
        fun capture(): SimklWorkOrigin? {
            val session = SimklAuthManager.session() ?: return null
            val ticket = LibraryStore.captureWriteTicket() ?: return null
            return forTicket(ticket, session)
        }
        fun forTicket(ticket: LibraryWriteTicket, session: SimklSession): SimklWorkOrigin? {
            val account = ticket.account ?: return null
            if (ticket.profile != session.profile || account.profileId != session.profile) return null
            session.requireCurrent()
            return SimklWorkOrigin(session.profile, scopeKey(account), session.key)
        }
    }
}
