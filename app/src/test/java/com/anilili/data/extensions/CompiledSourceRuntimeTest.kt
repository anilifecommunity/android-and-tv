package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.settings.CompiledSourceChoices
import com.anilili.data.storage.MediaDatabase
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real controller/registry/private owners with an inert SDK provider, never live site execution. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CompiledSourceRuntimeTest {
    private var profile = "viewer"
    private val decisions = MutableStateFlow(CompiledSourceChoices())
    private val disabled = mutableSetOf<String>()
    private val constructed = AtomicInteger()
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var database: MediaDatabase
    private lateinit var runtime: CompiledSourceRuntime
    private lateinit var controller: SourceSessionController
    private lateinit var inventory: KotatsuBundledInventory
    private var configure: (KotatsuCatalogTest.Api) -> Unit = {}
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        check(context.getDatabasePath("compiled-runtime.db").parentFile!!.let { it.isDirectory || it.mkdirs() })
        database = MediaDatabase(context, "compiled-runtime.db")
        preferences = NativeSourcePreferences(context) { profile }
        inventory = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        runtime = CompiledSourceRuntime(preferences, { inventory }, { expected -> check(expected == profile); decisions.value }, { profile }, true,
            userAgent = { "Fixture UA" }, parserFactory = { _, source ->
                constructed.incrementAndGet(); KotatsuCatalogTest.Api(source).also(configure)
            })
        controller = SourceSessionController(ExtensionRepositoryRegistry(database), true, 8, 35, "arm64-v8a", { profile },
            { it !in disabled }, { error("Signed settings must not be used for compiled sources") }, decisions,
            MutableStateFlow(false), { error("Signed bootstrap must not run") }, compiledRuntime = runtime)
    }
    @After fun close() = runBlocking<Unit> { controller.close(); preferences.pause(); database.close() }
    private fun metadata() = inventory.sources.first { !it.broken && it.locale == "en" && it.contentType == "MANGA" }

    @Test fun inventoryIsInertAndActualCatalogueUsesTheThirdControllerArm() = runBlocking<Unit> {
        val sources = controller.installedSources(profile)
        assertEquals(983, sources.size)
        assertEquals(0, constructed.get())
        val owner = metadata().ownerKey
        val catalogue = SourceCatalogRepository(controller)
        val first = catalogue.search(owner, "compiled-test", "query", 1, expectedProfile = profile)
        assertEquals("kotatsu", first.items.single().ref.sourceRef!!.engine)
        assertEquals(profile, first.items.single().profileId)
        val next = catalogue.search(owner, "compiled-test", "query", 2, continuation = first.continuation, expectedProfile = profile)
        assertEquals(2, requireNotNull(next.continuation).rawOffset)
        val detail = catalogue.detail(owner, "compiled-test", first.items.single())
        assertEquals(first.items.single().ref.target, detail.item.ref.target)
        assertEquals(3, constructed.get())
        val broken = inventory.sources.first { it.broken }
        assertTrue(runCatching { runtime.load(profile, broken.ownerKey) }.isFailure)
        assertEquals(3, constructed.get())
    }

    @Test fun disabledRemovedAndConfigurationChangedSourcesCannotReuseOldAuthority() = runBlocking<Unit> {
        val owner = metadata().ownerKey
        val catalogue = SourceCatalogRepository(controller)
        val first = catalogue.search(owner, "scope-test", "query", 1)
        disabled += owner
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", first.items.single()) }.isFailure)
        assertEquals(1, constructed.get()); disabled.clear()
        decisions.value = decisions.value.change(owner, false, 1)
        assertTrue(controller.installedSources(profile).none { it.ownerKey == owner })
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", first.items.single()) }.isFailure)
        decisions.value = decisions.value.change(owner, true, 2)
        assertTrue(runCatching { catalogue.search(owner, "scope-test", "query", 2, continuation = first.continuation) }.isFailure)
        val restored = catalogue.search(owner, "scope-test", "query", 1)
        preferences.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use {
            assertTrue(it.getSharedPreferences(KotatsuSourceConfig.namespace(metadata().originalName), 0).edit().putString("domain", "changed.example").commit())
        }
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", restored.items.single()) }.isFailure)
        assertEquals(2, constructed.get())
        profile = "other-profile"
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", restored.items.single()) }.isFailure)
        assertEquals(2, constructed.get())
    }

    @Test fun staleNonCancellableSuccessCannotPublishAfterTheProfileMoved() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        configure = { api -> api.getListOverride = { _, _, _ ->
            entered.complete(Unit); withContext(NonCancellable) { release.await(); api.rows }
        } }
        val owner = metadata().ownerKey
        val call = async { runCatching { SourceCatalogRepository(controller).search(owner, "late-result", "query", 1) } }
        withTimeout(15_000) { entered.await() }
        profile = "other-profile"
        release.complete(Unit)
        assertTrue(withTimeout(5000) { call.await() }.isFailure)
    }
}
