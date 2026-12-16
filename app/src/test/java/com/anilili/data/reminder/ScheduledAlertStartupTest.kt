package com.anilili.data.reminder

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ScheduledAlertStartupTest {
    @Test fun aColdAlarmWaitsForTheActualProfileAndNeverConsumesTheWrongPersonsReminder() = runBlocking<Unit> {
        val ready = CompletableDeferred<Boolean>()
        var profile = "default"; var consumed = false
        val delivery = async { deliverOwnedScheduledAlert("one", { ready.await() }, { profile }) { consumed = true } }
        yield(); assertFalse(consumed)
        profile = "two"; ready.complete(true)
        assertEquals(ScheduledAlertOutcome.REVIEW_ORIGIN, delivery.await()); assertFalse(consumed)
        profile = "one"
        assertEquals(ScheduledAlertOutcome.DELIVERED, deliverOwnedScheduledAlert("one", { true }, { profile }) { consumed = true })
        assertTrue(consumed)
    }

    @Test fun failedStartupRetainsTheAlarmWithoutReadingAnUninitializedProfile() = runBlocking<Unit> {
        assertEquals(ScheduledAlertOutcome.RETRY_STARTUP, deliverOwnedScheduledAlert("one", { false },
            { fail("Profile read before startup"); "default" }) { fail("Failed startup consumed alarm") })
    }

    @Test fun aHistoricalUnownedAlarmCannotBeReassignedToTheCurrentProfile() = runBlocking<Unit> {
        assertEquals(ScheduledAlertOutcome.REVIEW_ORIGIN, deliverOwnedScheduledAlert(null, { true }, { "one" }) { fail("Legacy alarm adopted") })
    }
}
