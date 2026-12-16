package com.anilili.data.pairing

import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.StaleAccountScopeException
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BrowserDeviceLinkTest {
    private class Harness(val scenario: BrowserLinkFixtureCase = BrowserLinkFixtureCase.APPROVE) : AutoCloseable {
        var clock = 0L
        var profile = "one"
        var commits = 0
        var rejectCommit = false
        val waits = mutableListOf<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fixture = BrowserLinkFixture(scenario) { clock }
        fun controller(transport: BrowserLinkTransport = fixture, pause: suspend (Long) -> Unit = { waits += it; clock += it },
            requireOwner: suspend (BrowserLinkOwner) -> Unit = { if (it.ticket.profile != profile) throw StaleAccountScopeException() }) =
            BrowserDeviceLink(scope, transport,
                capture = { BrowserLinkOwner("Living room", LibraryWriteTicket(profile, 1, AccountScope(profile, null), null, null)) },
                requireOwner = requireOwner,
                commitFixture = { _, _ -> if (rejectCommit) throw IOException("Fixture local confirmation refused"); commits++ },
                now = { clock }, pause = pause)
        override fun close() { scope.cancel() }
    }

    @Test fun fixtureApprovalRequiresExplicitLocalConfirmationAndCanNeverProduceARealLinkedAccount() {
        Harness().use { test ->
            val controller = test.controller()
            controller.start()
            val review = controller.state.value as BrowserLinkState.Review
            assertEquals("Living room", review.profileName); assertEquals("Demo viewer", review.approval.accountName)
            assertEquals(0, test.commits)
            controller.confirmFixture()
            assertTrue(controller.state.value is BrowserLinkState.FixtureLinked); assertEquals(1, test.commits)
            controller.confirmFixture(); assertEquals(1, test.commits)
        }
    }

    @Test fun unavailableProductionTransportDoesNotOpenCredentialsOrAttemptNetwork() {
        Harness().use { test ->
            val controller = test.controller(UnavailableBrowserLink)
            controller.start()
            assertSame(BrowserLinkState.Unsupported, controller.state.value)
            assertEquals(0, test.commits); assertTrue(test.waits.isEmpty())
        }
    }

    @Test fun offlineRetryKeepsTheSameGrantAndSlowdownIsRespectedBeforeTheNextPoll() {
        Harness(BrowserLinkFixtureCase.OFFLINE).use { test ->
            val controller = test.controller(); controller.start()
            val code = (controller.state.value as BrowserLinkState.Offline).code!!
            controller.retry()
            assertEquals(code.userCode, (controller.state.value as BrowserLinkState.Review).approval.userCode)
            controller.confirmFixture(); assertEquals(1, test.commits)
        }
        Harness(BrowserLinkFixtureCase.SLOW_DOWN).use { test ->
            val controller = test.controller(); controller.start()
            assertTrue(controller.state.value is BrowserLinkState.Review)
            assertEquals(listOf(10_000L, 30_000L), test.waits)
        }
    }

    @Test fun expiryDenialAndRevocationDoNotCommitOrDeleteAnything() {
        for ((scenario, expected) in listOf(
            BrowserLinkFixtureCase.EXPIRE to BrowserLinkState.Expired,
            BrowserLinkFixtureCase.DENY to BrowserLinkState.Denied,
            BrowserLinkFixtureCase.REVOKE to BrowserLinkState.Revoked)) {
            Harness(scenario).use { test ->
                val controller = test.controller(); controller.start()
                assertSame(expected, controller.state.value); controller.confirmFixture(); assertEquals(0, test.commits)
            }
        }
    }

    @Test fun offlineCodeExpiresWithoutAnotherNetworkCallAndCannotBeRetriedAfterwards() {
        Harness(BrowserLinkFixtureCase.OFFLINE).use { test ->
            val controller = test.controller(); controller.start()
            val code = (controller.state.value as BrowserLinkState.Offline).code!!
            test.clock = code.expiresAtMs; controller.expireIfNeeded()
            assertSame(BrowserLinkState.Expired, controller.state.value)
            controller.retry(); assertSame(BrowserLinkState.Expired, controller.state.value); assertEquals(0, test.commits)
        }
    }

    @Test fun theOriginalProfileMustStillOwnTheGrantBeforeAPollOrConfirmation() {
        Harness().use { test ->
            val controller = test.controller(pause = { test.clock += it; test.profile = "another" })
            controller.start(); assertSame(BrowserLinkState.ChangedOwner, controller.state.value); assertEquals(0, test.commits)
        }
        Harness().use { test ->
            val controller = test.controller(); controller.start(); test.profile = "another"
            controller.confirmFixture(); assertSame(BrowserLinkState.ChangedOwner, controller.state.value); assertEquals(0, test.commits)
        }
    }

    @Test fun aFailedLocalConfirmationKeepsTheReviewedAccountForRetryWithoutAnEarlyLinkedBadge() {
        Harness().use { test ->
            val controller = test.controller(); controller.start(); test.rejectCommit = true
            controller.confirmFixture(); assertTrue(controller.state.value is BrowserLinkState.Review); assertEquals(0, test.commits)
            test.rejectCommit = false; controller.confirmFixture()
            assertTrue(controller.state.value is BrowserLinkState.FixtureLinked); assertEquals(1, test.commits)
        }
    }

    @Test fun aLateNonCancellableApprovalAfterBackCannotAdoptTheSession() = runBlocking<Unit> {
        Harness().use { test ->
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val transport = object : BrowserLinkTransport by test.fixture {
                override suspend fun poll(grant: BrowserLinkGrant): BrowserLinkPoll = withContext(NonCancellable) {
                    entered.complete(Unit); release.await()
                    BrowserLinkPoll.Approved(BrowserLinkApproval(grant.requestId, grant.userCode, "https://anilife.cc", "anilife-tv-fixture",
                        "Demo viewer", "Demo profile", "Demo TV"))
                }
            }
            val controller = test.controller(transport); controller.start(); entered.await()
            controller.cancel(); release.complete(Unit); yield()
            assertSame(BrowserLinkState.Cancelled, controller.state.value); assertEquals(0, test.commits)
        }
    }

    @Test fun anOldOwnerFailureCannotReplaceTheNewGrantOrItsReviewedAccount() = runBlocking<Unit> {
        Harness().use { test ->
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var calls = 0
            val controller = test.controller(requireOwner = {
                calls++
                if (calls == 2) withContext(NonCancellable) { entered.complete(Unit); release.await(); throw StaleAccountScopeException() }
            })
            controller.start(); entered.await(); controller.start()
            assertTrue(controller.state.value is BrowserLinkState.Review)
            release.complete(Unit); yield()
            assertTrue(controller.state.value is BrowserLinkState.Review)
            controller.confirmFixture(); assertEquals(1, test.commits)
        }
    }

    @Test fun QRAndPublicStateExcludeThePollingProofAndRejectRedirectsFragmentsAndExtraParameters() = runBlocking<Unit> {
        Harness().use { test ->
            val grant = test.fixture.authorize("Living room")
            assertFalse(grant.secret.value.contains(grant.requestId))
            assertFalse(grant.display().verificationUri.contains(grant.secret.value))
            assertFalse(grant.toString().contains(grant.secret.value)); assertFalse(grant.display().toString().contains(grant.secret.value))
            val valid = grant.verificationUri
            for (uri in listOf(valid.replaceFirst("https:", "http:"), valid.replace("anilife.cc", "anilife.cc.evil.example"),
                "$valid&token=private", "$valid#private", valid.replace("https://", "https://user@"))) {
                assertThrows(IllegalArgumentException::class.java) { BrowserLinkGrant(grant.requestId, grant.secret, grant.userCode, uri, grant.expiresAtMs, grant.intervalMs) }
            }
            test.fixture.poll(grant); assertTrue(test.fixture.poll(grant) is BrowserLinkPoll.Approved)
            try { test.fixture.poll(grant); fail("Used fixture code replayed") } catch (_: IllegalStateException) {}
        }
    }

    @Test fun approvalForAnotherRequestIssuerOrClientIsRejectedBeforeReview() {
        for (wrong in listOf("request", "issuer", "client")) Harness().use { test ->
            val transport = object : BrowserLinkTransport by test.fixture {
                override suspend fun poll(grant: BrowserLinkGrant) = BrowserLinkPoll.Approved(BrowserLinkApproval(
                    if (wrong == "request") "another-request" else grant.requestId, grant.userCode,
                    if (wrong == "issuer") "https://evil.example" else "https://anilife.cc",
                    if (wrong == "client") "other-client" else "anilife-tv-fixture", "Demo viewer", "Demo profile", "Demo TV"))
            }
            val controller = test.controller(transport); controller.start()
            assertSame(BrowserLinkState.Failed, controller.state.value); assertEquals(0, test.commits)
        }
    }
}
