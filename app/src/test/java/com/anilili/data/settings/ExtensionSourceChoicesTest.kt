package com.anilili.data.settings

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.stringPreferencesKey
import com.anilili.data.storage.validatePortableSetting
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtensionSourceChoicesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val first = "1".repeat(64)
    private val second = "2".repeat(64)
    private val disabled = stringPreferencesKey("extension_disabled_sources_v1")
    private val priority = stringPreferencesKey("extension_source_priority_v1")

    @Test fun missingChoicesAreEnabledButDamagedChoicesCannotReactivateSources() {
        assertEquals(ExtensionSourceChoices(emptySet(), emptyList()), decodeExtensionSourceChoices(null, null))
        assertEquals(ExtensionSourceChoices(setOf(first), listOf(second, first)), decodeExtensionSourceChoices(first, "$second,$first"))
        for (raw in listOf("bad", "$first,", "$first,$first", "A".repeat(64), ("a".repeat(64) + ",").repeat(4097))) {
            assertNull(decodeExtensionSourceChoices(raw, ""))
        }
        assertNull(decodeExtensionSourceChoices("", (1..129).joinToString(",") { it.toString(16).padStart(64, '0') }))
    }

    @Test fun profileChoicesSurviveReopenAndStayOutsideThePortableCloudContract() = runBlocking<Unit> {
        val file = temporary.root.resolve("source-choices.preferences_pb")
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        store.edit { it[disabled] = first; it[priority] = "$second,$first" }
        job.cancelAndJoin()
        val reopenedJob = SupervisorJob()
        try {
            val reopened = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + reopenedJob)) { file }
            val prefs = reopened.data.first()
            assertEquals(ExtensionSourceChoices(setOf(first), listOf(second, first)), decodeExtensionSourceChoices(prefs[disabled], prefs[priority]))
            for (key in listOf(disabled.name, priority.name)) {
                try { validatePortableSetting(key, JsonPrimitive(first)); fail("Local source choice entered Cloud Sync") }
                catch (_: IllegalArgumentException) { }
            }
            val other = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + reopenedJob)) { temporary.root.resolve("other.preferences_pb") }
            assertNull(other.data.first()[disabled])
        } finally { reopenedJob.cancelAndJoin() }
    }

    @Test fun safeReferencesTravelInLocalBackupsWithoutEncryptedSourceConfiguration() {
        val restored = mutablePreferencesOf()
        SettingsStore.applyRestoredSettings(restored, buildJsonObject {
            put(disabled.name, first); put(priority.name, second)
            put("extension_source_config_v1_$first", "private-value")
        })
        assertEquals(first, restored[disabled])
        assertEquals(second, restored[priority])
        assertFalse(restored.asMap().values.contains("private-value"))
    }
}
