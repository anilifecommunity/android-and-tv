package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.anilili.data.AppGraph
import com.anilili.data.extensions.CompiledSourceBrowserVisit
import com.anilili.data.extensions.CompiledSourceInventory
import com.anilili.data.extensions.CompiledBrowserRequest
import com.anilili.data.extensions.SourceBrowserRequestExpired
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*

@Composable
internal fun CompiledSourceBrowserDialog(source: CompiledSourceInventory, onDismiss: () -> Unit) {
    CompiledSourceBrowserPage(source, source.source.name, { AppGraph.openCompiledSourceBrowser(source) }, onDismiss, onDismiss)
}

@Composable
internal fun CompiledSourceBrowserDialog(request: CompiledBrowserRequest, onDismiss: () -> Unit, onDone: () -> Unit,
    beforeOpen: suspend () -> Unit = {}) {
    CompiledSourceBrowserPage(request, request.name, { beforeOpen(); AppGraph.openCompiledSourceBrowser(request) }, onDismiss, onDone)
}

@Composable
private fun CompiledSourceBrowserPage(key: Any, name: String, open: suspend () -> CompiledSourceBrowserVisit,
    onDismiss: () -> Unit, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var visit by remember { mutableStateOf<CompiledSourceBrowserVisit?>(null) }
    var loading by remember { mutableStateOf(true) }
    var closing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var opening by remember { mutableStateOf<Job?>(null) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var foreground by remember { mutableStateOf(lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false) }
    DisposableEffect(lifecycle) {
        var window: AutoCloseable? = null
        fun start() { foreground = true; if (window == null) window = com.anilili.data.extensions.SourceForegroundStatus.enter() }
        fun stop() { foreground = false; visit?.close(); window?.close(); window = null }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (foreground) start()
        onDispose {
            lifecycle?.removeObserver(observer)
            stop()
            visit?.let { owned -> AppGraph.cleanupNativeSources { owned.closeAndJoin() } }
        }
    }
    LaunchedEffect(key, foreground) {
        if (!foreground || closing) return@LaunchedEffect
        val job = currentCoroutineContext().job
        opening?.takeIf { it !== job }?.cancelAndJoin()
        opening = job
        loading = true
        try {
            visit?.closeAndJoin(); visit = null
            visit = open()
        }
        catch (_: SourceBrowserRequestExpired) { message = "This verification request expired. Close and retry the source." }
        catch (_: TimeoutCancellationException) { message = "The source website timed out. Close and try again." }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: LinkageError) { message = "This source browser is unavailable on this device's WebView." }
        catch (_: Exception) { message = "The source website could not be opened. Private browser support in Android WebView is required." }
        finally { if (opening === job) { opening = null; loading = false } }
    }
    fun leave(done: Boolean) {
        if (closing) return
        if (done && visit?.state?.value?.let { it.ready && !it.closed } != true) return
        closing = true
        scope.launch {
            try {
                opening?.cancelAndJoin()
                visit?.closeAndJoin()
                if (done) onDone() else onDismiss()
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!done) onDismiss()
                else message = "The source session could not be confirmed. Close this page and retry the source."
            }
            finally { closing = false }
        }
    }
    val browserState = visit?.state?.collectAsState()?.value
    MidnightPage(onDismiss = { leave(false) }) {
        Text(name, style = MaterialTheme.typography.headlineSmall)
        Text("Sign in or complete the source's verification, then return to browsing.")
        if (loading || closing) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { MidnightInlineNotice(it) }
        visit?.let { owned ->
            Text(owned.host, style = MaterialTheme.typography.bodySmall)
            browserState?.message?.let { MidnightInlineNotice(it) }
            if (browserState?.let { it.ready && !it.closed } == true) {
                AndroidView(factory = { context -> android.widget.FrameLayout(context).apply {
                    if (!owned.state.value.closed) addView(owned.view, android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
                } }, modifier = Modifier.weight(1f).fillMaxWidth(), onRelease = { it.removeAllViews() })
                MidnightQuietAction("Back in website", {
                    if (!owned.state.value.closed) runCatching { if (owned.view.canGoBack()) owned.view.goBack() }
                }, enabled = !closing)
            } else Text("Source website closed.")
        }
        MidnightFilledAction("Done", { leave(true) }, enabled = !loading && !closing && browserState?.let { it.ready && !it.closed } == true)
        MidnightQuietAction("Cancel", { leave(false) }, enabled = !closing)
    }
}
