@file:OptIn(com.lagradost.cloudstream3.Prerelease::class, com.lagradost.cloudstream3.UnsafeSSL::class)

package cc.anilife.runtime

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.insecureApp
import com.lagradost.cloudstream3.utils.DataStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class PluginContextLifetimeTest {
    /** A scoped fixture only; production still needs its existing encrypted configuration owner. */
    private fun context(label: String): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("fixture_${label}_$name", mode)
    }

    @Test fun concurrentPackagesCannotRebindAnotherActiveSdkCall() = runBlocking<Unit> {
        val previous = RuntimeEnvironment.getApplication()
        CloudStreamApp.setContext(previous)
        val one = context("one"); val two = context("two")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val first = async {
            CloudStreamApp.withPluginContext(one) {
                CloudStreamApp.setKey("shared-key", "first")
                entered.complete(Unit); release.await()
                assertSame(one, CloudStreamApp.getContext())
                assertEquals("first", CloudStreamApp.getKey<String>("shared-key"))
            }
        }
        entered.await()
        val secondEntered = CompletableDeferred<Unit>()
        val second = async {
            CloudStreamApp.withPluginContext(two) {
                secondEntered.complete(Unit)
                assertNull(CloudStreamApp.getKey<String>("shared-key"))
                CloudStreamApp.setKey("shared-key", "second")
            }
        }
        yield(); assertFalse(secondEntered.isCompleted)
        release.complete(Unit); first.await(); second.await()
        assertEquals("first", DataStore.getKeyForFixture(one, "shared-key"))
        assertEquals("second", DataStore.getKeyForFixture(two, "shared-key"))
        assertSame(previous, CloudStreamApp.getContext())
    }

    @Test fun cancellationReleasesTheSdkContextAndAllowsTheNextPackage() = runBlocking<Unit> {
        val previous = RuntimeEnvironment.getApplication()
        CloudStreamApp.setContext(previous)
        val one = context("cancelled"); val two = context("after-cancel")
        val entered = CompletableDeferred<Unit>()
        val first = launch {
            CloudStreamApp.withPluginContext(one) { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        val second = async {
            CloudStreamApp.withPluginContext(two) { assertSame(two, CloudStreamApp.getContext()) }
        }
        first.cancelAndJoin(); withTimeout(5000) { second.await() }
        assertSame(previous, CloudStreamApp.getContext())
    }

    @Test fun failureAndUnexpectedGlobalRebindingRestoreThePreviousContext() = runBlocking<Unit> {
        val previous = RuntimeEnvironment.getApplication()
        CloudStreamApp.setContext(previous)
        val one = context("failure"); val other = context("foreign")
        assertTrue(runCatching { CloudStreamApp.withPluginContext(one) { error("fixture") } }.isFailure)
        assertSame(previous, CloudStreamApp.getContext())
        assertTrue(runCatching {
            CloudStreamApp.withPluginContext(one) { CloudStreamApp.setContext(other); "must not publish" }
        }.isFailure)
        assertSame(previous, CloudStreamApp.getContext())
    }

    @Test fun sourceNetworkDefaultsCannotLeakToTheNextPackageAndPreviousGlobalsAreRestored() = runBlocking<Unit> {
        val original = app; val originalInsecure = insecureApp
        val headers = original.defaultHeaders; val cookies = original.defaultCookies
        CloudStreamApp.withPluginContext(context("network-one")) {
            assertNotSame(original, app); assertSame(app, insecureApp)
            app.defaultHeaders = mapOf("Authorization" to "private-fixture")
            app.defaultCookies = mapOf("session" to "private-fixture")
        }
        CloudStreamApp.withPluginContext(context("network-two")) {
            assertFalse(app.defaultHeaders.containsKey("Authorization")); assertTrue(app.defaultCookies.isEmpty())
        }
        assertSame(original, app); assertSame(originalInsecure, insecureApp)
        assertEquals(headers, original.defaultHeaders); assertEquals(cookies, original.defaultCookies)
    }

    @Test fun cancellationAndNetworkRebindingRestoreBothClientsAndTlsBypassIsRejectedBeforeRequest() = runBlocking<Unit> {
        val original = app; val originalInsecure = insecureApp
        val entered = CompletableDeferred<Unit>()
        val caller = launch { CloudStreamApp.withPluginContext(context("network-cancel")) { entered.complete(Unit); awaitCancellation() } }
        entered.await(); caller.cancelAndJoin()
        assertSame(original, app); assertSame(originalInsecure, insecureApp)
        assertTrue(runCatching { CloudStreamApp.withPluginContext(context("network-rebind")) { app = original } }.isFailure)
        assertSame(original, app); assertSame(originalInsecure, insecureApp)
        CloudStreamApp.withPluginContext(context("network-tls")) {
            val failure = runCatching { app.get("https://fixture.example/", verify = false) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
    }

    private fun DataStore.getKeyForFixture(context: Context, key: String): String? =
        mapper.readValue(getSharedPrefs(context).getString(key, null), String::class.java)

    @Test fun sdkAndWeakContextFollowCoroutineDispatcherChangesAndChildCalls() = runBlocking<Unit> {
        val source = context("dispatch-owned")
        val originalWeak = com.lagradost.api.ctx
        CloudStreamApp.withPluginContext(source) {
            val requests = app
            withContext(Dispatchers.Default) {
                assertSame(source, CloudStreamApp.getContext())
                assertSame(source, com.lagradost.api.getContext())
                assertSame(source, com.lagradost.api.ctx?.get())
                assertSame(requests, app)
                coroutineScope {
                    async(Dispatchers.IO) {
                        assertSame(source, com.lagradost.api.getContext())
                        assertSame(requests, insecureApp)
                        CloudStreamApp.setKey("owned", "fixture")
                    }.await()
                }
            }
            assertEquals("fixture", CloudStreamApp.getKey<String>("owned"))
            com.lagradost.api.setContext(java.lang.ref.WeakReference<Any>(source))
            assertTrue(runCatching { com.lagradost.api.ctx = null }.isFailure)
        }
        assertSame(originalWeak, com.lagradost.api.ctx)
    }

    @Test fun unrelatedThreadCannotObserveTheActivePackageContextOrNetworkDefaults() = runBlocking<Unit> {
        val fallback = RuntimeEnvironment.getApplication()
        CloudStreamApp.setContext(fallback)
        val original = app
        val originalWeak = com.lagradost.api.ctx?.get()
        CloudStreamApp.withPluginContext(context("thread-owned")) {
            app.defaultCookies = mapOf("private" to "fixture")
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    assertSame(fallback, CloudStreamApp.getContext())
                    assertSame(originalWeak, com.lagradost.api.getContext())
                    assertSame(original, app)
                    assertFalse(app.defaultCookies.containsKey("private"))
                } catch (error: Throwable) { failure.set(error) }
            }
            worker.start(); worker.join(5000)
            assertFalse(worker.isAlive); failure.get()?.let { throw it }
        }
    }

    @Test fun detachedCoroutineCannotReuseAnExpiredSdkBindingDuringAnotherPackageCall() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        val detachedJob = SupervisorJob()
        lateinit var late: Deferred<Boolean>
        try {
            CloudStreamApp.withPluginContext(context("retired")) {
                late = CoroutineScope(currentCoroutineContext() + detachedJob).async(Dispatchers.Default) {
                    release.await()
                    runCatching { CloudStreamApp.getContext(); app; com.lagradost.api.getContext() }.isFailure
                }
            }
            CloudStreamApp.withPluginContext(context("next")) {
                release.complete(Unit)
                assertTrue(withTimeout(5000) { late.await() })
            }
        } finally { detachedJob.cancel() }
    }

    @Test fun rawSettingsCallbacksKeepOneOwnerAndCannotBorrowAnotherAfterRetirement() = runBlocking<Unit> {
        val slot = com.lagradost.cloudstream3.PluginSettingsCallbackOwner()
        assertNull(slot.current())
        val first = context("settings-first"); val second = context("settings-second")
        CloudStreamApp.withPluginContext(first) {
            val binding = com.lagradost.cloudstream3.PluginSdkBinding(first, app)
            slot.bind(binding)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    val owner = requireNotNull(slot.current())
                    assertSame(first, owner.context)
                    owner.context.getSharedPreferences("dialog", Context.MODE_PRIVATE).edit().putString("login", "owned").commit()
                } catch (error: Throwable) { failure.set(error) }
            }
            worker.start(); worker.join(5000); assertFalse(worker.isAlive); failure.get()?.let { throw it }
            assertEquals("owned", first.getSharedPreferences("dialog", Context.MODE_PRIVATE).getString("login", null))
            assertNull(second.getSharedPreferences("dialog", Context.MODE_PRIVATE).getString("login", null))
            binding.retire()
        }
        CloudStreamApp.withPluginContext(second) {
            assertTrue(runCatching { slot.current() }.isFailure)
            assertTrue(runCatching { slot.bind(com.lagradost.cloudstream3.PluginSdkBinding(second, app)) }.isFailure)
            assertSame(second, CloudStreamApp.getContext())
        }
    }

    @Test fun ordinaryProcessCannotEnableRawSettingsCallbackRouting() = runBlocking<Unit> {
        val client = okhttp3.OkHttpClient()
        var invoked = false
        try {
            assertTrue(runCatching {
                CloudStreamApp.withSettingsPluginNetwork(context("ordinary-process"), client) { invoked = true }
            }.isFailure)
            assertFalse(invoked)
        } finally { client.dispatcher.cancelAll(); client.connectionPool.evictAll() }
    }
}
