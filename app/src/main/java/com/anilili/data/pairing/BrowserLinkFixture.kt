package com.anilili.data.pairing

import java.io.IOException
import java.util.UUID

internal enum class BrowserLinkFixtureCase(val label: String) {
    APPROVE("Approve"), OFFLINE("Offline then retry"), SLOW_DOWN("Slow down"), DENY("Deny"), EXPIRE("Expire"), REVOKE("Revoked")
}

/** In-memory synthetic peer only. No HTTP, real account, bearer credential or native binding. */
internal class BrowserLinkFixture(private val scenario: BrowserLinkFixtureCase, private val now: () -> Long) : BrowserLinkTransport {
    override val capability = BrowserLinkCapability.TEST_FIXTURE
    private var active: BrowserLinkGrant? = null
    private var polls = 0
    private var consumed = false
    override suspend fun authorize(profileLabel: String): BrowserLinkGrant {
        require(profileLabel.isNotBlank() && profileLabel.length <= 120 && profileLabel.none { it.isISOControl() })
        val id = UUID.randomUUID().toString().replace("-", "")
        val code = "TEST-" + id.take(4).uppercase(java.util.Locale.ROOT)
        val grant = BrowserLinkGrant(id, BrowserLinkSecret("fixture-proof-${UUID.randomUUID()}"), code,
            "https://anilife.cc/__mock/device/verify?code=$code", now() + if (scenario == BrowserLinkFixtureCase.EXPIRE) 15_000 else 300_000, 10_000)
        active = grant; polls = 0; consumed = false
        return grant
    }
    override suspend fun poll(grant: BrowserLinkGrant): BrowserLinkPoll {
        check(grant === active && !consumed) { "Fixture grant already retired" }
        if (now() >= grant.expiresAtMs) { consumed = true; return BrowserLinkPoll.Expired }
        polls++
        if (scenario == BrowserLinkFixtureCase.OFFLINE && polls == 1) throw IOException("Fixture offline")
        if (scenario == BrowserLinkFixtureCase.SLOW_DOWN && polls == 1) return BrowserLinkPoll.SlowDown(30_000)
        if (polls == 1) return BrowserLinkPoll.Pending
        if (scenario == BrowserLinkFixtureCase.EXPIRE) return BrowserLinkPoll.Pending
        consumed = true
        return when (scenario) {
            BrowserLinkFixtureCase.DENY -> BrowserLinkPoll.Denied
            BrowserLinkFixtureCase.REVOKE -> BrowserLinkPoll.Revoked
            else -> BrowserLinkPoll.Approved(BrowserLinkApproval(grant.requestId, grant.userCode,
                "https://anilife.cc", "anilife-tv-fixture", "Demo viewer", "Demo profile", "Demo TV"))
        }
    }
    override suspend fun cancel(grant: BrowserLinkGrant) { if (active === grant) { active = null; consumed = true } }
}
