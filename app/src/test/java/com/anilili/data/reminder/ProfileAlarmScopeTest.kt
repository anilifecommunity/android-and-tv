package com.anilili.data.reminder

import android.app.Application
import com.anilili.data.profiles.Profiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ProfileAlarmScopeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Suppress("UNCHECKED_CAST")
    private val active get() = Profiles::class.java.getDeclaredField("_activeId").apply { isAccessible = true }.get(null) as MutableStateFlow<String?>
    private var originalProfile: String? = null
    private val originals = mutableMapOf<Pair<String, String>, String?>()

    @Before fun setUp() {
        originalProfile = active.value
        active.value = "one"
        val at = System.currentTimeMillis() / 1000 + 3600
        for ((file, key) in listOf("anilili_reminders" to "scheduled_records", "anilili_release_alerts" to "alarms")) {
            val prefs = context.getSharedPreferences(file, 0)
            originals[file to key] = prefs.getString(key, null)
            val rows = """[{"id":"shared","mediaId":21,"episode":1,"title":"One","airingAt":$at,"profileId":"one"},{"id":"shared","mediaId":21,"episode":1,"title":"Two","airingAt":$at,"profileId":"two"},{"id":"legacy","mediaId":22,"episode":2,"title":"Unknown","airingAt":$at}]"""
            assertTrue(prefs.edit().putString(key, rows).commit())
        }
    }

    @After fun tearDown() {
        active.value = originalProfile
        originals.forEach { (address, value) -> context.getSharedPreferences(address.first, 0).edit().putString(address.second, value).commit() }
        ReminderManager.init(context); AutomaticReleaseManager.init(context)
    }

    @Test fun completingOneProfilesManualReminderPreservesTheOtherAndUnownedRecords() {
        ReminderManager.init(context)
        assertEquals(setOf("shared"), ReminderManager.scheduled.value)
        ReminderManager.markDelivered("shared")
        assertTrue(ReminderManager.scheduled.value.isEmpty())
        assertEquals(setOf("two", null), owners("anilili_reminders", "scheduled_records"))
        active.value = "two"; ReminderManager.init(context)
        assertEquals(setOf("shared"), ReminderManager.scheduled.value)
    }

    @Test fun releaseDeliveryAndDisablingAlertsOnlyRemoveTheCurrentProfilesAlarms() {
        AutomaticReleaseManager.init(context)
        AutomaticReleaseManager.markDelivered("shared")
        assertEquals(setOf("two", null), owners("anilili_release_alerts", "alarms"))
        active.value = "two"; AutomaticReleaseManager.init(context); AutomaticReleaseManager.cancelAll()
        assertEquals(setOf<String?>(null), owners("anilili_release_alerts", "alarms"))
    }

    private fun owners(file: String, key: String) = Json.parseToJsonElement(context.getSharedPreferences(file, 0).getString(key, "[]")!!)
        .jsonArray.map { it.jsonObject["profileId"]?.jsonPrimitive?.contentOrNull }.toSet()
}
