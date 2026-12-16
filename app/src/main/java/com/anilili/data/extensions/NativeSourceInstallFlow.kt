package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** UI state retains the actual review, never SDK provider objects or serialized private settings. */
internal data class NativeSourceInstallState(val ticket: Long = 0, val working: Boolean = false,
    val review: NativeInstallReview? = null, val discovery: NativeDiscoveryReview? = null,
    val message: String? = null, val cancelling: Boolean = false, val reuseApproval: Boolean = false)

/** One existing installer owner across byte review, explicit code consent and final identity choice.
 * The product uses its process cleanup scope to await cancel even after the screen is destroyed.
 */
internal class NativeSourceInstallFlow(createInstaller: () -> NativePackageInstaller, private val profile: () -> String) {
    constructor(installer: NativePackageInstaller, profile: () -> String) : this({ installer }, profile)
    private val installer by lazy(createInstaller)
    private val mutex = Mutex()
    private val cancellation = Mutex()
    private val mutable = MutableStateFlow(NativeSourceInstallState())
    val state = mutable.asStateFlow()
    private var active: Job? = null
    private var closing = false
    private var generation = 0L

    suspend fun reviewOffer(offer: NativeRepositoryOfferState) = prepare { installer.review(offer) }
    suspend fun reviewInstalled(parent: NativeParentState, rollback: Boolean = false, reuseApproval: Boolean = false) =
        prepare(reuseApproval) { installer.reviewInstalled(parent, rollback) }

    private suspend fun prepare(reuseApproval: Boolean = false, load: suspend () -> NativeInstallReview) = coroutineScope {
        val originalProfile = profile()
        val ticket = mutex.withLock {
            check(!closing && active == null && mutable.value.review == null && mutable.value.discovery == null)
            (++generation).also { mutable.value = NativeSourceInstallState(it, working = true, reuseApproval = reuseApproval); active = currentCoroutineContext().job }
        }
        var prepared: NativeInstallReview? = null
        var published = false
        try {
            val review = load().also { prepared = it }
            ensureActive(); check(profile() == originalProfile)
            mutex.withLock {
                check(!closing && ticket == generation)
                mutable.value = NativeSourceInstallState(ticket, working = true, review = review, reuseApproval = reuseApproval); published = true
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure(ticket, "Package could not be reviewed. Refresh its repository or review the installed package again.") }
        finally { withContext(NonCancellable) {
            try { if (!published) prepared?.close() } finally { finishAction(ticket) }
        } }
    }

    /** existingGrant is only for rediscovery of the current profile's already-approved exact code. */
    suspend fun discover(ticket: Long, existingGrant: Boolean = false, repair: Boolean = false) = coroutineScope {
        require(!existingGrant || !repair)
        val review = mutex.withLock {
            requireTicket(ticket); check(active == null && !closing)
            requireNotNull(mutable.value.review).also { active = currentCoroutineContext().job; mutable.value = mutable.value.copy(working = true, message = null) }
        }
        var prepared: NativeDiscoveryReview? = null
        var published = false
        try {
            val discovery = (if (repair) installer.repairAndDiscoverApproved(review)
                else if (existingGrant) installer.rediscoverInstalled(review) else installer.discoverApproved(review)).also { prepared = it }
            ensureActive(); check(profile() == review.review.stamp.profileId)
            mutex.withLock {
                requireTicket(ticket); check(!closing)
                mutable.value = NativeSourceInstallState(ticket, working = true, discovery = discovery); published = true
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure(ticket, "Source discovery failed or its approval changed. Review the package again. Your library is preserved.", clear = true) }
        finally { withContext(NonCancellable) {
            try { if (!published) { prepared?.cancel(); review.close() } }
            finally { finishAction(ticket) }
        } }
    }

    suspend fun commit(ticket: Long, choices: Map<String, String>) = coroutineScope {
        val discovery = mutex.withLock {
            requireTicket(ticket); check(active == null && !closing)
            requireNotNull(mutable.value.discovery).also { active = currentCoroutineContext().job; mutable.value = mutable.value.copy(working = true, message = null) }
        }
        var attempted = false
        try {
            if (profile() != discovery.installation.review.stamp.profileId) {
                attempted = true; error("Native package review profile changed")
            }
            // Invalid choices remain editable and do not consume the retained review.
            discovery.discovery.finish(choices)
            attempted = true
            installer.commit(discovery, choices)
            mutex.withLock { if (ticket == generation) mutable.value = NativeSourceInstallState(ticket, working = true, message = "Native sources installed for this profile.") }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            failure(ticket, if (attempted) "Installation changed before saving. Review the package again. Your library is preserved."
                else "Give each configured source a distinct stable identity before saving.", clear = attempted)
        } finally { withContext(NonCancellable) {
            try { if (attempted) discovery.cancel() } finally { finishAction(ticket) }
        } }
    }

    /** A stale dismissal cannot discard a later review; never hold the state mutex while joining. */
    suspend fun cancel(ticket: Long) = withContext(NonCancellable) { cancellation.withLock {
        val job = mutex.withLock {
            if (mutable.value.ticket != ticket) return@withContext
            closing = true; mutable.value = mutable.value.copy(working = true, cancelling = true)
            active.also { it?.cancel() }
        }
        job?.join()
        val held = mutex.withLock { mutable.value }
        try { try { held.discovery?.cancel() } finally { held.review?.close() } }
        finally { mutex.withLock {
            if (mutable.value.ticket == ticket) mutable.value = NativeSourceInstallState(ticket)
            active = null; closing = false
        } }
    } }

    private fun requireTicket(ticket: Long) { check(ticket == generation && ticket == mutable.value.ticket) { "Native package review changed" } }
    private suspend fun finishAction(ticket: Long) = mutex.withLock {
        if (ticket == generation) { active = null; mutable.value = mutable.value.copy(working = closing, cancelling = closing) }
    }
    private suspend fun failure(ticket: Long, message: String, clear: Boolean = false) = mutex.withLock {
        if (ticket == generation) mutable.value = if (clear) NativeSourceInstallState(ticket, working = true, message = message)
            else mutable.value.copy(message = message)
    }
}
