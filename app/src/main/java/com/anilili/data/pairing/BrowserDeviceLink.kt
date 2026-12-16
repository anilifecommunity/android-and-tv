package com.anilili.data.pairing

import com.anilili.data.library.LibraryWriteTicket
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class BrowserLinkCapability { UNSUPPORTED, TEST_FIXTURE }
internal class BrowserLinkOwner(val profileName: String, val ticket: LibraryWriteTicket) {
    override fun toString() = "BrowserLinkOwner"
}
internal class BrowserLinkSecret(internal val value: String) {
    init { require(value.length in 16..512) }
    override fun toString() = "BrowserLinkSecret"
}
internal class BrowserLinkGrant(val requestId: String, val secret: BrowserLinkSecret, val userCode: String,
    val verificationUri: String, val expiresAtMs: Long, val intervalMs: Long) {
    init {
        require(requestId.matches(Regex("[A-Za-z0-9_-]{16,80}")))
        require(userCode.matches(Regex("[A-Z0-9]{4}-[A-Z0-9]{4}")))
        val uri = URI(verificationUri)
        require(uri.scheme == "https" && uri.host == "anilife.cc" && uri.port == -1 && uri.rawUserInfo == null && uri.rawFragment == null)
        // Fixture-only route. A production verification path needs the released native contract.
        require(uri.rawPath == "/__mock/device/verify" && uri.rawQuery == "code=$userCode")
        require(intervalMs in 10_000L..60_000L && expiresAtMs >= 0)
    }
    fun display() = BrowserLinkCode(userCode, verificationUri, expiresAtMs)
    override fun toString() = "BrowserLinkGrant"
}
internal class BrowserLinkCode(val userCode: String, val verificationUri: String, val expiresAtMs: Long) {
    override fun toString() = "BrowserLinkCode"
}
internal class BrowserLinkApproval(val requestId: String, val userCode: String, val issuer: String, val client: String,
    val accountName: String, val remoteProfileName: String, val deviceName: String) {
    init { require(listOf(accountName, remoteProfileName, deviceName).all { label ->
        label.isNotBlank() && label.length <= 120 && label.none { it.isISOControl() }
    }) }
    override fun toString() = "BrowserLinkApproval"
}
internal sealed interface BrowserLinkPoll {
    data object Pending : BrowserLinkPoll
    class SlowDown(val intervalMs: Long) : BrowserLinkPoll
    class Approved(val approval: BrowserLinkApproval) : BrowserLinkPoll
    data object Denied : BrowserLinkPoll
    data object Expired : BrowserLinkPoll
    data object Revoked : BrowserLinkPoll
}
internal interface BrowserLinkTransport {
    val capability: BrowserLinkCapability
    suspend fun authorize(profileLabel: String): BrowserLinkGrant
    suspend fun poll(grant: BrowserLinkGrant): BrowserLinkPoll
    suspend fun cancel(grant: BrowserLinkGrant)
}
internal object UnavailableBrowserLink : BrowserLinkTransport {
    override val capability = BrowserLinkCapability.UNSUPPORTED
    override suspend fun authorize(profileLabel: String): BrowserLinkGrant = error("Native device contract unavailable")
    override suspend fun poll(grant: BrowserLinkGrant): BrowserLinkPoll = error("Native device contract unavailable")
    override suspend fun cancel(grant: BrowserLinkGrant) = Unit
}
internal sealed interface BrowserLinkState {
    data object Idle : BrowserLinkState
    data object Unsupported : BrowserLinkState
    data object Requesting : BrowserLinkState
    class Pending(val code: BrowserLinkCode, val profileName: String) : BrowserLinkState { override fun toString() = "BrowserLinkPending" }
    class Offline(val code: BrowserLinkCode?) : BrowserLinkState { override fun toString() = "BrowserLinkOffline" }
    data object Expired : BrowserLinkState
    data object Cancelled : BrowserLinkState
    data object Denied : BrowserLinkState
    data object Revoked : BrowserLinkState
    data object ChangedOwner : BrowserLinkState
    data object Failed : BrowserLinkState
    class Review(val approval: BrowserLinkApproval, val profileName: String) : BrowserLinkState { override fun toString() = "BrowserLinkReview" }
    data object Committing : BrowserLinkState
    class FixtureLinked(val accountName: String, val remoteProfileName: String, val localProfileName: String) : BrowserLinkState {
        override fun toString() = "BrowserLinkFixtureLinked"
    }
}

/** One visible-screen grant. No credential persistence, background scheduler or production identity service. */
internal class BrowserDeviceLink(private val scope: CoroutineScope, private val transport: BrowserLinkTransport,
    private val capture: suspend () -> BrowserLinkOwner, private val requireOwner: suspend (BrowserLinkOwner) -> Unit,
    private val commitFixture: suspend (BrowserLinkOwner, BrowserLinkApproval) -> Unit,
    private val now: () -> Long, private val pause: suspend (Long) -> Unit = { delay(it) }) {
    private val _state = MutableStateFlow<BrowserLinkState>(BrowserLinkState.Idle)
    val state = _state.asStateFlow()
    private var epoch = 0L
    private var job: Job? = null
    private var grant: BrowserLinkGrant? = null
    private var owner: BrowserLinkOwner? = null
    private var approval: BrowserLinkApproval? = null

    fun start() {
        retire()
        if (transport.capability == BrowserLinkCapability.UNSUPPORTED) { _state.value = BrowserLinkState.Unsupported; return }
        val request = epoch
        _state.value = BrowserLinkState.Requesting
        job = scope.launch {
            try {
                val captured = capture()
                requireOwner(captured)
                val issued = transport.authorize(captured.profileName)
                if (request != epoch) return@launch
                require(issued.expiresAtMs - now() in 1L..600_000L) { "Invalid grant lifetime" }
                owner = captured; grant = issued
                poll(request, captured, issued)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IOException) { if (request == epoch) _state.value = BrowserLinkState.Offline(grant?.display()) }
            catch (_: Exception) { if (request == epoch) _state.value = BrowserLinkState.Failed }
        }
    }

    fun retry() {
        if (_state.value !is BrowserLinkState.Offline && _state.value != BrowserLinkState.Failed) return
        if (job?.isActive == true) return
        val current = grant; val captured = owner
        if (current == null || captured == null) { start(); return }
        val request = epoch
        job = scope.launch {
            try { poll(request, captured, current) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IOException) { if (request == epoch) _state.value = BrowserLinkState.Offline(current.display()) }
            catch (_: Exception) { if (request == epoch) _state.value = BrowserLinkState.Failed }
        }
    }

    private suspend fun current(request: Long, captured: BrowserLinkOwner, issued: BrowserLinkGrant): Boolean {
        if (request != epoch) return false
        if (now() >= issued.expiresAtMs) { _state.value = BrowserLinkState.Expired; release(); return false }
        try { requireOwner(captured) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (offline: IOException) { throw offline }
        catch (_: Exception) {
            if (request == epoch) { _state.value = BrowserLinkState.ChangedOwner; release() }
            return false
        }
        return request == epoch
    }

    private suspend fun poll(request: Long, captured: BrowserLinkOwner, issued: BrowserLinkGrant) {
        var interval = issued.intervalMs
        while (current(request, captured, issued)) {
            _state.value = BrowserLinkState.Pending(issued.display(), captured.profileName)
            pause(minOf(interval, issued.expiresAtMs - now()).coerceAtLeast(0))
            if (!current(request, captured, issued)) return
            val result = transport.poll(issued)
            if (!current(request, captured, issued)) return
            when (result) {
                BrowserLinkPoll.Pending -> Unit
                is BrowserLinkPoll.SlowDown -> interval = maxOf(interval + 5_000, result.intervalMs).coerceAtMost(600_000)
                is BrowserLinkPoll.Approved -> {
                    val received = result.approval
                    require(received.requestId == issued.requestId && received.userCode == issued.userCode &&
                        received.issuer == "https://anilife.cc" && received.client == "anilife-tv-fixture") { "Approval context mismatch" }
                    approval = received
                    _state.value = BrowserLinkState.Review(received, captured.profileName)
                    return
                }
                BrowserLinkPoll.Denied -> { _state.value = BrowserLinkState.Denied; release(); return }
                BrowserLinkPoll.Expired -> { _state.value = BrowserLinkState.Expired; release(); return }
                BrowserLinkPoll.Revoked -> { _state.value = BrowserLinkState.Revoked; release(); return }
            }
        }
    }

    fun confirmFixture() {
        if (_state.value !is BrowserLinkState.Review) return
        check(transport.capability == BrowserLinkCapability.TEST_FIXTURE)
        val captured = owner ?: return; val issued = grant ?: return; val received = approval ?: return
        val request = epoch
        _state.value = BrowserLinkState.Committing
        job = scope.launch {
            try {
                if (!current(request, captured, issued)) return@launch
                commitFixture(captured, received)
                if (!current(request, captured, issued)) return@launch
                _state.value = BrowserLinkState.FixtureLinked(received.accountName, received.remoteProfileName, captured.profileName)
                release()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (request == epoch) _state.value = BrowserLinkState.Review(received, captured.profileName) }
        }
    }

    fun cancel() { retire(); _state.value = BrowserLinkState.Cancelled }
    fun expireIfNeeded() {
        if (grant?.let { now() >= it.expiresAtMs } == true) { retire(); _state.value = BrowserLinkState.Expired }
    }
    private fun release() { grant = null; owner = null; approval = null }
    private fun retire() {
        epoch++; job?.cancel(); job = null
        val old = grant; release()
        if (old != null) scope.launch { withTimeoutOrNull(2_000) {
            try { transport.cancel(old) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Local retirement already prevents adoption; server expiry remains authoritative. */ }
        } }
    }
}
