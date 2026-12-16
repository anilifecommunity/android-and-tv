package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceForegroundStatus
import com.anilili.data.extensions.SourcePageImage
import com.anilili.data.library.SourceGroup
import com.anilili.data.model.MediaTarget
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.CancellationException

private data class CoverRequest(val account: AccountScope, val groupId: String, val mode: String, val asset: String?,
    val revision: Long, val configuration: Long, val registry: Long, val hideAdult: Boolean, val dub: Boolean, val active: Boolean)
private class CoverLoad(val request: CoverRequest, val image: SourcePageImage?, val message: String?, val member: MediaTarget? = null)

/** One visible group's artwork uses the same current authority and local-byte renderer as source details. */
@Composable
internal fun SourceGroupCover(account: AccountScope, group: SourceGroup) {
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    val preferDub by SettingsStore.preferDub.collectAsState()
    var active by remember(account, group.id) { mutableStateOf(false) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(lifecycle, account, group.id) {
        var window: AutoCloseable? = null
        fun start() { if (window == null) window = SourceForegroundStatus.enter(); active = true }
        fun stop() { active = false; window?.close(); window = null }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) start()
        onDispose { lifecycle?.removeObserver(observer); stop() }
    }
    val request = CoverRequest(account, group.id, group.coverMode, group.coverAssetId, revision, configuration, registry, hideAdult, preferDub, active)
    val load by produceState<CoverLoad?>(null, request) {
        if (!active) return@produceState
        try {
            AppGraph.requireReadingAccount(account)
            val ref = AppGraph.sourceGroups.coverMember(account, group.id, hideAdult)
            val previous = value
            if (ref != null && previous?.image != null && previous.member == ref.target && previous.request.copy(revision = revision) == request) {
                try {
                    AppGraph.sourceSessions.requireCurrent(requireNotNull(previous.image.authority))
                    AppGraph.requireReadingAccount(account)
                    value = CoverLoad(request, previous.image, previous.message, ref.target)
                    return@produceState
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Reload a retired source receipt instead of reusing its artwork. */ }
            }
            val saved = ref?.let { AppGraph.sourceLibrary.open(account, it) }
            if (saved == null) value = CoverLoad(request, null, "No available group artwork on this device.")
            else {
                val installed = AppGraph.sourceSessions.installedSources(account.profileId).firstOrNull { it.ownerKey == saved.ownerKey && it.active }
                checkNotNull(installed)
                val detail = AppGraph.sourceCatalog.detail(installed.ownerKey, "group-cover:${group.id}", saved.item,
                    if (preferDub) "dub" else "sub")
                AppGraph.requireReadingAccount(account)
                check(detail.item.ref.target == saved.item.ref.target)
                check(!SettingsStore.hideAdultContent.value || detail.item.isAdult == false)
                value = CoverLoad(request, detail.item.cover, if (detail.item.cover == null) "This source has no cover artwork." else null, ref?.target)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = CoverLoad(request, null, "Group artwork is unavailable. Open the title from its original source to review it.") }
    }
    val current = load?.takeIf { it.request == request && active }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        current?.image?.let { SourceArtwork(it, Modifier.size(96.dp, 144.dp).clip(MaterialTheme.shapes.small), account) }
        Text(current?.message ?: if (current?.image != null) "Group cover" else "Loading group artwork…", style = MaterialTheme.typography.bodyMedium)
    }
}
