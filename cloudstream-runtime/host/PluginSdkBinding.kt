package com.lagradost.cloudstream3

import android.content.Context
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.io.Closeable
import java.util.WeakHashMap
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.PluginRegistrationKind
import kotlinx.coroutines.*
import okhttp3.Request
import java.util.concurrent.atomic.AtomicBoolean

/** Routing only: approved native code is not an Android security sandbox. */
internal class PluginSdkBinding(val context: Context, val requests: Requests, val browser: PluginBrowserFactory? = null) :
    ThreadContextElement<PluginSdkBinding?>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PluginSdkBinding> {
        private val thread = ThreadLocal<PluginSdkBinding?>()
        private val settings = PluginSettingsCallbackOwner()
        fun current(): PluginSdkBinding? = (thread.get() ?: settings.current())?.requireActive()
        internal fun bindSettings(binding: PluginSdkBinding) = settings.bind(binding)
    }
    @Volatile private var active = true
    private val browserLock = Any()
    private val opening = mutableSetOf<Job>()
    private val browsers = mutableSetOf<PluginBrowserSession>()
    internal fun requireActive() = also { check(active) { "Native SDK call has ended" } }
    @Volatile internal var registration: PluginRegistrationState? = null
    fun retire() { synchronized(browserLock) { active = false }; registration?.active = false; registration = null }
    suspend fun openBrowser(context: Context, request: Request): PluginBrowserSession {
        val job = currentCoroutineContext().job
        synchronized(browserLock) { check(active && opening.size + browsers.size < 4); opening += job }
        var created: PluginBrowserSession? = null
        var published = false
        try {
            val original = requireNotNull(browser) { "Native browser needs its private owner" }.open(context, request).also { created = it }
            currentCoroutineContext().ensureActive()
            val owned = object : PluginBrowserSession {
                private val closed = AtomicBoolean(false)
                private val drained = CompletableDeferred<Unit>()
                override val view get() = original.view
                override suspend fun beforeRequest(request: Request, relevant: Boolean) { requireActive(); check(!closed.get()); original.beforeRequest(request, relevant) }
                override suspend fun close() {
                    val session = this
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (!closed.compareAndSet(false, true)) { drained.await(); return@withContext }
                        try { original.close(); drained.complete(Unit) }
                        catch (error: Throwable) { drained.completeExceptionally(error); throw error }
                        finally { synchronized(browserLock) { browsers.remove(session) } }
                    }
                }
            }
            synchronized(browserLock) { check(active); browsers += owned; published = true }
            return owned
        } finally {
            try { if (!published) withContext(NonCancellable + Dispatchers.Main.immediate) { created?.close() } }
            finally { synchronized(browserLock) { opening.remove(job) } }
        }
    }
    /** Includes detached SDK users: no owned browser survives the immutable binding's retirement. */
    suspend fun drainBrowsers() = withContext(NonCancellable) {
        val current = currentCoroutineContext()[Job]
        val jobs = synchronized(browserLock) { opening.filter { it !== current } }
        jobs.forEach { it.cancel() }; jobs.joinAll()
        val held = synchronized(browserLock) { browsers.toList() }
        var failure: Throwable? = null
        for (browser in held) try { withContext(Dispatchers.Main.immediate) { browser.close() } }
        catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun updateThreadContext(context: CoroutineContext): PluginSdkBinding? =
        thread.get().also { thread.set(this) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: PluginSdkBinding?) { thread.set(oldState) }
}

/** One immutable owner for raw UI callbacks in a verified, single-use settings process.
 * Keep the retired binding until process death so a late callback cannot borrow unbound defaults.
 */
internal class PluginSettingsCallbackOwner {
    @Volatile private var owner: PluginSdkBinding? = null
    @Synchronized fun bind(binding: PluginSdkBinding) {
        check(owner == null) { "Native settings process was already used" }
        owner = binding
    }
    fun current(): PluginSdkBinding? = owner?.requireActive()
}

internal actual fun currentPluginRequests(): Requests? = PluginSdkBinding.current()?.requests
internal actual fun requireUnboundPluginRequests() {
    check(PluginSdkBinding.current() == null) { "Native source cannot replace its SDK network binding" }
}

internal fun currentPluginContext(): Context? = PluginSdkBinding.current()?.context
internal fun requireMatchingPluginContext(context: Context?): Boolean {
    val bound = currentPluginContext() ?: return false
    check(context === bound) { "Native source cannot replace its SDK context binding" }
    return true
}

internal class PluginRegistrationState(val token: String) {
    @Volatile var active = true
    var providers = 0
    var extractors = 0
}

internal object PluginRegistrations {
    // Values must not retain their classloader key or private Context. Old live classes stay retired.
    private val owners = WeakHashMap<ClassLoader, PluginRegistrationState>()
    fun bind(loader: ClassLoader, token: String): Closeable {
        require(token.matches(Regex("[0-9a-f]{64}:[0-9a-f-]{36}")))
        val binding = requireNotNull(PluginSdkBinding.current()) { "Native registration needs an owned SDK call" }
        val state = synchronized(owners) {
            check(binding.registration == null && loader !in owners) { "Native classloader registration scope was already used" }
            PluginRegistrationState(token).also { owners[loader] = it; binding.registration = it }
        }
        return Closeable { synchronized(owners) {
            state.active = false
            if (binding.registration === state) binding.registration = null
        } }
    }
    fun withCurrent(plugin: BasePlugin, kind: PluginRegistrationKind, action: () -> Unit) = synchronized(owners) {
        val state = owners[plugin.javaClass.classLoader]
        if (state != null) {
            check(state.active && PluginSdkBinding.current()?.registration === state
                && (plugin.filename == null || plugin.filename == state.token)) { "Native provider registration is outside its owned load" }
            // Reserve attempts before SDK callbacks/getters can throw after a partial mutation.
            when (kind) {
                PluginRegistrationKind.PROVIDER -> { check(state.providers < 128) { "Native provider registration limit" }; state.providers++ }
                PluginRegistrationKind.EXTRACTOR -> { check(state.extractors < 256) { "Native extractor registration limit" }; state.extractors++ }
            }
        }
        action()
    }
}
