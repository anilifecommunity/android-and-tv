package com.anilili.data.extensions

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** A fresh process per source settings visit; no application graph or copied preference database. */
class NativeSettingsActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dismissed = CompletableDeferred<Unit>()
    private val connected = CompletableDeferred<Unit>()
    private var privateContext: NativeSettingsPrivateContext? = null
    private var client: NativeSettingsBinderClient? = null
    private var runner: Job? = null
    private var bound = false
    private var ownsProcess = false
    private var finished = false
    private lateinit var status: TextView
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) { connected.complete(Unit) }
        override fun onServiceDisconnected(name: ComponentName?) { requestClose() }
        override fun onBindingDied(name: ComponentName?) { requestClose() }
        override fun onNullBinding(name: ComponentName?) { requestClose() }
    }

    override fun getApplicationContext(): Context = privateContext ?: super.getApplicationContext()
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        privateContext?.getSharedPreferences(name, mode) ?: super.getSharedPreferences(name, mode)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else
            (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
                ?.singleOrNull { it.pid == Process.myPid() }?.processName
        if (process != "$packageName:native_settings" || !claimed.compareAndSet(false, true)) {
            finished = true; super.finish(); return
        }
        ownsProcess = true
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestClose()
        })
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply { text = "Opening source settings…"; gravity = Gravity.CENTER }
        val close = Button(this).apply { text = "Close"; setOnClickListener { requestClose() } }
        layout.addView(status); layout.addView(close); setContentView(layout); close.requestFocus()
        runner = scope.launch {
            var transport: NativeSettingsBinderClient? = null
            var remote: NativeSettingsPrivateContext? = null
            try {
                // Recreated screens must start from Sources with fresh approval, never saved code.
                check(savedInstanceState == null)
                val binder = requireNotNull(intent.extras?.getBinder(EXTRA_CAPABILITY))
                bound = bindService(Intent(this@NativeSettingsActivity, NativeSettingsOwnerService::class.java), connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
                check(bound); withTimeout(15_000) { connected.await() }
                val owner = NativeSettingsBinderClient(binder, {
                    privateContext?.retire()
                    Handler(Looper.getMainLooper()).post { requestClose() }
                }).also { transport = it; client = it }
                val launch = withContext(Dispatchers.IO) { NativeSettingsLaunch.decode(owner.descriptor()) }
                configureNativeSettingsBrowser(this@NativeSettingsActivity, launch.browserDomain)
                val context = NativeSettingsPrivateContext(this@NativeSettingsActivity, owner).also { remote = it; privateContext = it }
                val files = NativeExtensionFiles(context)
                val recovery = NativeRuntimeRecovery(context, launch.host, launch.abi)
                val loader = CloudStreamPluginLoader(files, context, recovery = recovery)
                NativeSourceNetwork(context).use { network ->
                    val archive = withContext(Dispatchers.IO) {
                        CloudStreamArchive.inspect(files, launch.code.artifact, launch.code.entryClass, launch.code.nativeVersion).also {
                            require(it.requiresResources == launch.code.requiresResources)
                        }
                    }
                    loader.withPlugin(archive, launch.code.packageKey, this@NativeSettingsActivity,
                        requireCurrent = { context.requireCurrent() }, network = network.client, dedicatedSettings = true,
                        browser = NativeSourceBrowserFactory(context, settingsDirectory = true)) { loaded ->
                        withContext(Dispatchers.Main.immediate) {
                            val visit = nativeSettingsCookieVisit(context, context)
                            val show: suspend () -> Unit = {
                                loaded.openSettings(this@NativeSettingsActivity)
                                status.text = if (visit == null) "${launch.source.name} · Private browser login transfer is unavailable on this device." else launch.source.name
                                dismissed.await()
                            }
                            if (visit == null) show() else visit.run(loaded.settingsBrowserUrl(launch.source), show)
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: NativeSettingsBrowserUnavailable) {
                status.text = "This device cannot open private source settings. Your saved settings are unchanged."
                dismissed.await()
            }
            catch (_: Exception) {
                status.text = "Source settings closed. Return to Sources to retry."
                dismissed.await()
            } finally {
                // withPlugin has drained beforeUnload/SDK registrations before this acknowledgement.
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try { remote?.retire() } finally {
                        try { transport?.close() } finally {
                            if (bound) { bound = false; runCatching { unbindService(connection) } }
                            finishOwnedProcess()
                        }
                    }
                }
            }
        }
    }

    private fun requestClose() { dismissed.complete(Unit); runner?.cancel() }
    override fun finish() { if (ownsProcess && !finished) requestClose() else super.finish() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); requestClose() }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A recreated screen always needs a fresh capability; do not persist plugin form values.
        outState.clear(); outState.putBoolean("nativeSettingsRetry", true)
    }
    override fun onDestroy() { if (ownsProcess) requestClose(); super.onDestroy() }
    private fun finishOwnedProcess() {
        if (finished) return
        finished = true; super.finish()
        // No future source/profile may reuse this process's native classes or raw callbacks.
        if (ownsProcess) Process.killProcess(Process.myPid())
    }
    companion object {
        internal const val EXTRA_CAPABILITY = "com.anilili.native.settings.capability"
        private val claimed = AtomicBoolean(false)
    }
}
