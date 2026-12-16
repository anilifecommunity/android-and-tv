package com.anilili.data.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.anilili.data.auth.AccountService
import org.junit.Assert.*
import org.junit.Test

class TrackerCompletionPreferencesTest {
    private val ani = booleanPreferencesKey("anilist_completion_enabled")
    private val mal = booleanPreferencesKey("mal_completion_enabled")
    @Test fun legacyConsentBelongsOnlyToTheOriginalPrimaryAndIsNotReassignedOnLaterLogin() {
        for (service in AccountService.entries) {
            val prefs = mutablePreferencesOf()
            SettingsStore.migrateTrackerCompletionPreferences(prefs, service)
            assertEquals(service == AccountService.ANILIST, prefs[ani])
            assertEquals(service == AccountService.MAL, prefs[mal])
            SettingsStore.migrateTrackerCompletionPreferences(prefs, if (service == AccountService.ANILIST) AccountService.MAL else AccountService.ANILIST)
            assertEquals(service == AccountService.ANILIST, prefs[ani])
            assertEquals(service == AccountService.MAL, prefs[mal])
        }
    }
    @Test fun guestStartsWithNoDestinationAndExplicitIndependentRestoredChoicesAreKept() {
        val prefs = mutablePreferencesOf()
        SettingsStore.migrateTrackerCompletionPreferences(prefs, null)
        assertFalse(prefs[ani]!!); assertFalse(prefs[mal]!!)
        prefs[ani] = false; prefs[mal] = true
        SettingsStore.migrateTrackerCompletionPreferences(prefs, AccountService.ANILIST)
        assertFalse(prefs[ani]!!); assertTrue(prefs[mal]!!)
        assertTrue(SettingsStore.backupKeys.containsAll(listOf(ani, mal)))
    }
}
