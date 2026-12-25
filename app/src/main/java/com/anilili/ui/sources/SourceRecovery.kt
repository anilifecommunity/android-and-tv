package com.anilili.ui.sources

import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaUnitRef
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ProviderFallback
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal data class RecoveryUnit(
    val account: AccountScope, val owner: String, val lifecycle: Long, val configuration: String?,
    val unit: MediaUnitRef, val season: Long?, val episode: String?, val format: String?, val title: String,
) {
    override fun toString() = "RecoveryUnit"
}

private fun SourceMediaUnit.identity(account: AccountScope, provider: InstalledExtensionSource) =
    RecoveryUnit(account, provider.ownerKey, provider.lifecycle, configurationSha256, ref, season, ordinal, media.format, title)

internal class RecoveryTitle(val detail: SourceMediaDetail, val units: List<SourceMediaUnit>)

internal fun matchingTracks(original: SourceVideoSource, next: SourceVideoSource,
    preferredAudio: String = "", preferredSubtitle: String = ""): Boolean =
    original.audio != SourceVideoAudio.UNKNOWN && original.audio == next.audio &&
        original.audioTracks.isEmpty() && next.audioTracks.isEmpty() &&
        compatibleTracks(original.audioLanguage, next.audioLanguage,
            original.subtitles.map { it.language }, next.subtitles.map { it.language }, preferredAudio, preferredSubtitle)

internal class SourceRecovery(private val video: SourceVideoState) {
    private val original = video.result.authority
    private val from = video.unit.identity(video.account, original.installation)
    private val route = "video-recovery:${original.installation.ownerKey}"
    private val category = if (video.preferredDub) "dub" else "sub"
    private val player get() = AppGraph.sourceVideoPlayback
    private val catalog get() = AppGraph.sourceCatalog
    private val privateSession get() = video.privateSession || IncognitoMode.on
    private val mode get() = SettingsStore.providerFallback.value

    private suspend fun guard(source: InstalledExtensionSource, automatic: Boolean) {
        currentCoroutineContext().ensureActive()
        check(mode != ProviderFallback.DISABLED && (!automatic || mode == ProviderFallback.AUTOMATIC && !privateSession))
        check(video.stamp == (Profiles.activeId.value to SettingsStore.extensionConfigurationRevision.value))
        check(video.unit.media.kind == MediaKind.ANIME || SettingsStore.contentAvailability.value.moviesAndTv)
        check(source.active && source.ownerKey != from.owner &&
            SettingsStore.extensionSourceChoices.value?.disabled?.contains(source.ownerKey) == false)
        AppGraph.requireReadingAccount(video.account)
        AppGraph.sourceSessions.requireCurrent(original)
        check(AppGraph.sourceSessions.installedSources(video.account.profileId).contains(source))
        check(player.state.value?.video === video)
    }

    private fun allowed(item: SourceMediaItem) = item.profileId == video.account.profileId &&
        item.ref.kind == video.unit.media.kind && (!SettingsStore.hideAdultContent.value || item.isAdult == false)

    suspend fun search(source: InstalledExtensionSource, automatic: Boolean = false): List<SourceMediaItem> {
        guard(source, automatic)
        // Bind the profile before sending the title, including on builds without catalog paging.
        val result = AppGraph.sourceSessions.callWithReceipt(source.ownerKey, route, SourceMethod.SEARCH,
            buildJsonArray {
                add(video.title.take(512))
                add(1)
                add(buildJsonObject { put("category", category) })
            }, expectedProfile = video.account.profileId)
        check(result.installation == source)
        val origin = SourceCatalogOrigin(source.baseUrl, result.source, result.profileId,
            result.configurationSha256, result.resources)
        val items = decodeSourceMediaPage(origin, result.value).items
        AppGraph.sourceSessions.requireCurrent(result)
        guard(source, automatic)
        return items.filter(::allowed).distinctBy { it.ref.target }.take(24)
    }

    suspend fun episodes(source: InstalledExtensionSource, item: SourceMediaItem, automatic: Boolean = false): RecoveryTitle {
        guard(source, automatic)
        check(allowed(item))
        val detail = catalog.detail(source.ownerKey, route, item, category)
        check(allowed(detail.item))
        guard(source, automatic)
        val units = detail.units ?: catalog.units(source.ownerKey, route, detail.item, category)
        guard(source, automatic)
        return RecoveryTitle(detail, units.filter { it.profileId == video.account.profileId &&
            it.media.target == detail.item.ref.target && it.unavailable == null })
    }

    suspend fun automatic(providers: List<InstalledExtensionSource>, position: Long): Boolean {
        if (privateSession || mode != ProviderFallback.AUTOMATIC || player.arrivedAutomatically(video)) return false
        val confirmed = editions.destination(from) ?: return false
        val source = providers.singleOrNull { it.ownerKey == confirmed.owner && it.lifecycle == confirmed.lifecycle }
            ?: return false
        val item = search(source, true).singleOrNull {
            it.ref.target == confirmed.unit.media && it.configurationSha256 == confirmed.configuration
        } ?: return false
        val title = episodes(source, item, true)
        val unit = title.units.singleOrNull { it.identity(video.account, source) == confirmed } ?: return false
        return switch(source, title, unit, position, true)
    }

    suspend fun switch(source: InstalledExtensionSource, title: RecoveryTitle, unit: SourceMediaUnit,
        position: Long, automatic: Boolean = false): Boolean {
        guard(source, automatic)
        check(allowed(title.detail.item) && unit in title.units)
        val target = unit.identity(video.account, source)
        val result = catalog.streams(source.ownerKey, route, unit, category)
        val previous = video.result.sources[video.selected]
        val candidates = result.sources
        val matching = candidates.indices.firstOrNull { i ->
            sourceVideoSupported(candidates[i]) && matchingTracks(previous, candidates[i],
                SettingsStore.preferredAudioLanguage.value.storedValue, SettingsStore.preferredSubtitleLanguage.value.storedValue)
        }
        if (automatic && mode.recovery(matching != null && editions.destination(from) == target) != RecoveryAction.RESUME)
            return false
        val index = matching ?: initialSourceVideo(candidates, video.requestedQuality, video.preferredDub)
            ?: error("Unsupported video")
        guard(source, automatic)
        player.capture()
        player.flush()?.await()
        check(!player.saveFailed.value)
        val origin = AppGraph.videoProgress.captureProgressOrigin(video.account)
        var pending: SourceVideoMedia? = null
        try {
            val media = withContext(Dispatchers.IO) {
                sourceVideoMedia(candidates[index], AppGraph.sourceSessions.videoTransport(result, index) {
                    AppGraph.requireReadingAccount(video.account)
                }).also { pending = it }
            }
            val history = AppGraph.sourceLibrary.prepareHistory(video.account, source, title.detail.item, unit, privateSession)
            val neighbours = withContext(Dispatchers.Default) { sourceVideoNeighbours(title.units, unit) }
            AppGraph.sourceSessions.requireCurrent(result.authority)
            guard(source, automatic)
            check(result.authority.installation == source && allowed(title.detail.item))
            val next = SourceVideoState(unit, result, index, media, video.account, video.stamp, position.coerceAtLeast(0),
                title.detail.item.title, privateSession, neighbours.first, neighbours.second, history = history,
                origin = origin, requestedQuality = video.requestedQuality, preferredDub = video.preferredDub,
                manualSource = true, resumePlayWhenReady = true, recoveredAutomatically = automatic)
            player.adopt(next, title.detail, title.units, recovery = true, automatic = automatic)
            pending = null
            if (!privateSession && !automatic && from.season == target.season && from.episode == target.episode &&
                from.format == target.format) editions.confirm(from, target)
            return true
        } finally { pending?.close() }
    }

    private companion object {
        val editions = ConfirmedDestinations<RecoveryUnit>()
    }
}
