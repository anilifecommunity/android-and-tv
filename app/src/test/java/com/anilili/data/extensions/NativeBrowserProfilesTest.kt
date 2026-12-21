package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.storage.MediaDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real registry transactions and fake platform metadata; actual Chromium remains tester-owned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeBrowserProfilesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var profiles: NativeBrowserProfiles
    private val first = NativePreferenceStamp("viewer", "a".repeat(64), 0)
    private val second = NativePreferenceStamp("other-viewer", "a".repeat(64), 0)
    private val published = mutableListOf<String>()
    private val platform = Platform()
    private class Platform : NativeBrowserProfileAccess {
        val present = linkedSetOf<String>()
        val busy = mutableSetOf<String>()
        val deleted = mutableListOf<String>()
        override fun names() = present.toList()
        override fun delete(name: String) {
            check(name !in busy) { "Platform profile still loaded" }
            deleted += name; present.remove(name)
        }
    }
    @Before fun open() {
        context.deleteDatabase("native-browser-owners.db")
        database = MediaDatabase(context, "native-browser-owners.db"); profiles = NativeBrowserProfiles(database)
    }
    @After fun close() = runBlocking<Unit> {
        platform.busy.clear()
        published.forEach { profiles.retire(it, platform) }
        database.close(); context.deleteDatabase("native-browser-owners.db")
    }
    private suspend fun reserve(stamp: NativePreferenceStamp = first, limit: Int = 4): String {
        var name: String? = null
        profiles.reserve(stamp, platform, limit, {}) { published += it.name; name = it.name }
        return requireNotNull(name)
    }

    @Test fun markerIsDurableBeforePlatformCreationAndNeverMintsAGrantOrLibraryChange() = runBlocking<Unit> {
        val registry = database.registryChanges.value; val library = database.libraryChanges.value
        val name = reserve()
        assertTrue(platform.present.isEmpty())
        val marker = NativeBrowserProfiles(database).records(first.profileId).single()
        assertEquals(name, marker.name); assertEquals(first.packageKey, marker.packageKey)
        assertTrue(name.startsWith("anilife_sdk_${nativeSettingsBrowserDomain(first.profileId, first.packageKey)}_"))
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM extension_native_code_grants", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
        assertEquals(registry, database.registryChanges.value); assertEquals(library, database.libraryChanges.value)
        assertTrue(runCatching { database.purgeInactiveProfile("viewer", setOf("guest", "local-profile")) { "other-viewer" } }.isFailure)
        platform.present += name
        assertTrue(profiles.retire(name, platform)); assertTrue(profiles.records().isEmpty())
        database.purgeInactiveProfile("viewer", setOf("guest", "local-profile")) { "other-viewer" }
    }

    @Test fun activeOtherProfileAndUnrelatedBrowserDataSurviveExactOwnerCleanup() = runBlocking<Unit> {
        val one = reserve(); platform.present += one
        val two = reserve(second); platform.present += two
        platform.present += "application-login-profile"
        assertTrue(runCatching { profiles.removeInactive("viewer", {}) { platform } }.isFailure)
        assertTrue(one in platform.present); assertTrue(two in platform.present)
        platform.busy += one
        assertFalse(profiles.retire(one, platform)); assertEquals(2, profiles.records().size)
        assertTrue(runCatching { profiles.removeInactive("viewer", {}) { platform } }.isFailure)
        platform.busy -= one
        assertEquals(1, profiles.removeInactive("viewer", {}) { platform })
        assertEquals(listOf(two), profiles.records().map { it.name })
        assertTrue(two in platform.present); assertTrue("application-login-profile" in platform.present)
    }

    @Test fun cancelledClaimRetainsOriginalOwnerAndBlocksUnsupportedProfileRemoval() = runBlocking<Unit> {
        var checks = 0
        assertTrue(runCatching {
            profiles.reserve(first, platform, 4, { if (++checks == 3) throw CancellationException("fixture ownership retired") }) {
                error("A retired owner must not publish a browser")
            }
        }.isFailure)
        assertEquals(1, NativeBrowserProfiles(database).records("viewer").size)
        assertTrue(platform.present.isEmpty())
        assertTrue(runCatching { profiles.removeInactive("viewer", {}) { null } }.isFailure)
        assertEquals(1, profiles.records("viewer").size)
        assertEquals(1, profiles.removeInactive("viewer", {}) { platform })
        assertTrue(profiles.records().isEmpty())
    }

    @Test fun lateRetirementCannotReleaseAnotherLiveBrowserAndOrphanReapingUsesOnlyReservedNames() = runBlocking<Unit> {
        val one = reserve(limit = 1); platform.present += one
        assertTrue(profiles.retire(one, platform))
        val legacy = "anilife_sdk_${java.util.UUID.randomUUID()}"
        platform.present += legacy; platform.present += "application-login-profile"
        val two = reserve(limit = 1); platform.present += two
        assertFalse(legacy in platform.present); assertTrue(legacy in platform.deleted)
        assertTrue(profiles.retire(one, platform))
        assertTrue(runCatching { reserve(limit = 1) }.isFailure)
        assertTrue(two in platform.present); assertTrue("application-login-profile" in platform.present)
    }

    @Test fun forgedDomainAndRevokedCleanupCannotRemoveAnotherOwner() = runBlocking<Unit> {
        val one = reserve(); platform.present += one
        assertTrue(runCatching { NativeBrowserProfile(one, second.profileId, second.packageKey) }.isFailure)
        assertTrue(runCatching { profiles.removeInactive("viewer", { error("Profile became active") }) { platform } }.isFailure)
        assertEquals(listOf(one), profiles.records().map { it.name }); assertTrue(one in platform.present)
    }

    @Test fun compiledBrowserReceiptParticipatesInCleanupWithoutAPackageGrant() = runBlocking<Unit> {
        val name = reserve(); platform.present += name; platform.busy += name
        assertFalse(profiles.retire(name, platform)); platform.busy.clear()
        val preferences = NativeSourcePreferences(context) { "other-viewer" }
        val registry = ExtensionRepositoryRegistry(database)
        val packages = registry.nativePackages(preferences)
        assertNull(packages.parent(first.packageKey))
        assertEquals(listOf(first.packageKey), packages.historicalPackages("viewer"))
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // A live/unknown process is deliberately rejected before invoking any platform API.
            // The existing historical owner union must include this browser-only receipt.
            for (present in listOf(true, null)) {
                val broker = NativeSettingsBroker(context, packages, preferences, NativeExtensionFiles(context), registry.changes,
                    lifetime, quiesce = { error("Cleanup must not load a source") }, processPresent = { present })
                assertTrue(runCatching { broker.removeInactiveBrowserData("viewer") { "other-viewer" } }.isFailure)
                assertEquals(listOf(name), profiles.records("viewer").map { it.name })
                assertTrue(name in platform.present)
            }
        } finally { lifetime.cancel() }
        assertEquals(1, profiles.removeInactive("viewer", {}) { platform })
        assertTrue(profiles.records("viewer").isEmpty())
    }
}
