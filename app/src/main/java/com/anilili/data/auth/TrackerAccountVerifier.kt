package com.anilili.data.auth

import android.os.SystemClock
import com.anilili.data.AppGraph
import com.anilili.data.remote.SimklClient
import com.anilili.data.storage.LegacyProgressService
import com.anilili.data.storage.LegacyTrackerTarget

/** An expiring current-recipient check. It never asserts who owned unverified historical work. */
internal class VerifiedTrackerDestination(val target: LegacyTrackerTarget, val accountHash: String,
    val displayName: String, private val checkSession: () -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime) {
    init {
        require(com.anilili.data.storage.TRACKER_KEY_PATTERN.matches(accountHash))
        require(displayName.isNotBlank() && displayName.length <= 180)
    }
    private val expiresAt = now() + 120_000L
    fun requireCurrent() {
        check(now() <= expiresAt) { "Account confirmation expired. Review the linked account again." }
        checkSession()
    }
    override fun toString() = "VerifiedTrackerDestination"
}

internal object TrackerAccountVerifier {
    suspend fun verify(service: LegacyProgressService): VerifiedTrackerDestination {
        val id: Long
        val name: String?
        val target: LegacyTrackerTarget
        val guard: () -> Unit
        if (service == LegacyProgressService.SIMKL) {
            val session = requireNotNull(SimklAuthManager.session()) { "Connect Simkl before reviewing this update." }
            val account = withSimklSession(session) { SimklClient.accountProfile() }
            id = requireNotNull(account.id) { "Simkl did not confirm the signed-in account." }
            name = account.name; target = LegacyTrackerTarget(service, session.key); guard = session::requireCurrent
        } else {
            val session = requireNotNull(AccountService.captureSession()?.takeIf { it.service == service.listService }) {
                "Connect the original list service before reviewing this update."
            }
            val viewer = withTrackerSession(session) {
                if (service == LegacyProgressService.ANILIST) requireNotNull(AppGraph.repository.viewer()) { "AniList did not confirm the signed-in account." }
                else AppGraph.repository.malViewer()
            }
            id = viewer.id.toLong(); name = viewer.name
            target = LegacyTrackerTarget(service, session.key); guard = session::requireCurrent
        }
        require(id > 0) { "The service did not confirm a valid account." }
        return VerifiedTrackerDestination(target, trackerSessionKey("${service.name}:$id"),
            "${name?.trim()?.take(128)?.takeIf { it.isNotBlank() } ?: "Account"} (#$id)", guard).also { it.requireCurrent() }
    }
}
