package com.anilili.playback

import com.anilili.data.AppGraph
import com.anilili.data.ProviderCatalog
import com.anilili.data.model.Category
import com.anilili.data.model.SourceVariant
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Refresh a signed URL once per episode, never change servers or open a challenge UI. */
internal suspend fun refreshSubtitleSource(metadata: EpisodeDownloadMetadata): EpisodeDownloadMetadata? {
    val provider = metadata.provider
    if (provider == "xfdm" && metadata.category == "sub") {
        return downloadSubtitleInventory(metadata.copy(subtitles = emptyList()))
    }
    if (ProviderCatalog.requiresResolverWebView(provider)) return null
    val category = Category.from(metadata.category)
    val variant = metadata.variant?.let(SourceVariant::fromRoute) ?: SourceVariant.defaultFor(category)
    val number = metadata.episodeNumber.toDoubleOrNull() ?: return null
    val repository = AppGraph.repository
    return withTimeoutOrNull(15_000) {
        val catalog = when (ProviderCatalog.sourceOf(provider)) {
            ProviderCatalog.Source.MIRURO -> repository.miruroEpisodes(metadata.anilistId)
            ProviderCatalog.Source.ANIVEXA -> repository.fastAnivexaEpisodes(metadata.anilistId, setOf(provider))
        }
        val lookup = ProviderCatalog.dubCapableCategory(provider, category)
        val episode = catalog.provider(provider)?.episodes(lookup)?.firstOrNull { it.number == number }
            ?: return@withTimeoutOrNull null
        val sources = repository.sources(episode.pipeId, provider, variant, metadata.anilistId,
            allowInteractiveChallenges = false)
        val stream = downloadSeedStream(provider, sources) ?: return@withTimeoutOrNull null
        metadata.copy(headers = stream.headers, referer = stream.referer, subtitles = sources.subtitles.map { it.downloadTrack() })
    }
}

internal class SubtitleHttpError(val status: Int) : IOException("Subtitle HTTP $status")

/** One recovery session per episode. Multiple languages share the single provider refresh. */
internal class OfflineSubtitleRecovery(
    private val metadata: EpisodeDownloadMetadata,
    private val cache: PlaybackSubtitleCache?,
    private val userAgent: String,
    private val refresh: suspend (EpisodeDownloadMetadata) -> EpisodeDownloadMetadata? = ::refreshSubtitleSource,
    private val fetch: suspend (String, Map<String, String>) -> ByteArray,
) {
    private var refreshed: EpisodeDownloadMetadata? = null
    private var attemptedRefresh = false

    private fun cached(track: EpisodeDownloadSubtitle): SubtitlePayload? {
        val bytes = cache?.read(metadata, track) ?: return null
        return runCatching { subtitlePayload(bytes, track.language) }.getOrNull()
    }

    suspend fun obtain(track: EpisodeDownloadSubtitle): SubtitlePayload {
        cached(track)?.let { return it }
        var failure = IOException("No usable subtitle URL")
        if (!track.url.startsWith("cached:")) {
            try {
                return request(metadata, track)
            } catch (error: IOException) {
                failure = error
                if (error is SubtitleHttpError && error.status == 429) throw error
            }
        }
        // Playback and download may have started together.
        cached(track)?.let { return it }
        if (!attemptedRefresh) {
            attemptedRefresh = true
            refreshed = try {
                refresh(metadata)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
        val fresh = refreshed ?: throw failure
        val replacement = fresh.subtitles.firstOrNull {
            subtitleStorageKey(fresh, it) == subtitleStorageKey(metadata, track)
        } ?: throw failure
        if (replacement.url == track.url && subtitleRequestHeaderProfiles(fresh, replacement, userAgent) ==
            subtitleRequestHeaderProfiles(metadata, track, userAgent)) throw failure
        return request(fresh, replacement)
    }

    private suspend fun request(source: EpisodeDownloadMetadata, track: EpisodeDownloadSubtitle): SubtitlePayload {
        val profiles = subtitleRequestHeaderProfiles(source, track, userAgent)
        val preferred = profiles.first()
        try {
            return subtitlePayload(fetch(track.url, preferred), track.language)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            val status = (error as? SubtitleHttpError)?.status
            val retry = when {
                status == 401 || status == 403 -> profiles.getOrNull(1) ?: throw error
                status == null || status == 408 || status in 500..599 -> {
                    delay(500)
                    preferred
                }
                else -> throw error
            }
            return subtitlePayload(fetch(track.url, retry), track.language)
        }
    }
}

// Keep the original request metadata readable. A signed, extensionless URL may turn out to
// contain ASS or SRT instead of the default WebVTT, even on a retry after process death.
internal fun EpisodeDownloadSubtitle.savedFile(directory: File): File? {
    val name = fileName ?: return null
    return sequenceOf(name, "$name.srt", "$name.vtt", "$name.ass", "$name.ttml")
        .map { File(directory, it) }.firstOrNull { it.length() > 0 }
}

internal fun EpisodeDownloadSubtitle.storageName(extension: String): String {
    val name = checkNotNull(fileName)
    return if (name.endsWith(".$extension", true)) name else "$name.$extension"
}
