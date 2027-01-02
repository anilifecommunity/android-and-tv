package com.anilili.playback

import com.anilili.data.AppGraph
import com.anilili.data.model.SourceVariant
import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Bounded locks let an explicit download reuse a fetch already in progress when the
// viewer taps Download. Always check the cache inside the lock.
private val trackLocks = Array(32) { Mutex() }

internal suspend fun <T> withSubtitleFetch(
    metadata: EpisodeDownloadMetadata,
    track: EpisodeDownloadSubtitle,
    action: suspend () -> T,
): T {
    val key = subtitleStorageKey(metadata, track)
    return trackLocks[key.hashCode().and(Int.MAX_VALUE) % trackLocks.size].withLock { action() }
}

internal fun SubtitleItem.downloadTrack() = EpisodeDownloadSubtitle(
    url, label, language, referer = referer, headers = headers, mimeType = mimeType,
)

/** Queueing from a season list never runs the watch screen's delayed XFDM lookup. */
internal suspend fun downloadSubtitleInventory(
    metadata: EpisodeDownloadMetadata,
    borrow: suspend (Int, Int) -> List<SubtitleItem> = { id, number ->
        AppGraph.repository.borrowedSubtitles(id, number)
    },
    resolve: suspend (EpisodeDownloadMetadata) -> EpisodeDownloadMetadata? = ::refreshSubtitleSource,
): EpisodeDownloadMetadata {
    if (metadata.subtitles.isNotEmpty() || metadata.hardSubsOnly) return metadata
    return try {
        withTimeoutOrNull(10_000L) {
            when {
                metadata.provider == "xfdm" && metadata.category == "sub" -> {
                    val number = metadata.episodeNumber.toDoubleOrNull() ?: return@withTimeoutOrNull null
                    if (number <= 0 || number != number.toInt().toDouble()) return@withTimeoutOrNull null
                    val borrowed = borrow(metadata.anilistId, number.toInt())
                    metadata.copy(subtitles = borrowed.map { it.downloadTrack() })
                }
                metadata.variant == SourceVariant.SOFT_SUB.route -> {
                    val fresh = resolve(metadata) ?: return@withTimeoutOrNull null
                    if (fresh.provider != metadata.provider || fresh.variant != metadata.variant ||
                        fresh.anilistId != metadata.anilistId || fresh.episodeNumber != metadata.episodeNumber ||
                        fresh.category != metadata.category) return@withTimeoutOrNull null
                    // Keep the original video's headers and URL, only repair its missing track list.
                    metadata.copy(subtitles = fresh.subtitles)
                }
                else -> null
            }
        } ?: metadata
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        metadata
    }
}

/** Fetch provider tracks the player did not select. Never open a local URI or an extension relay. */
internal suspend fun prefetchSubtitleFiles(
    cache: PlaybackSubtitleCache,
    metadata: EpisodeDownloadMetadata,
    stream: StreamItem,
    userAgent: String,
    enabled: () -> Boolean,
    fetch: suspend (String, Map<String, String>) -> ByteArray,
) {
    if (stream.isEmbed || !enabled()) return
    val video = stream.url.toHttpUrlOrNull() ?: return
    val tracks = metadata.subtitles.distinctBy { it.url }.distinctBy { it.trackKey() }
    for (track in tracks) {
        currentCoroutineContext().ensureActive()
        if (!enabled()) return
        val url = track.url.toHttpUrlOrNull() ?: continue
        if (url.host == "localhost" || url.host == "::1" || url.host.startsWith("127.") ||
            url.encodedPath.endsWith(".m3u8", true)) continue
        val sameOrigin = url.scheme == video.scheme && url.host == video.host && url.port == video.port
        val source = metadata.copy(referer = stream.referer, headers = if (sameOrigin) stream.headers else emptyMap())
        try {
            withSubtitleFetch(source, track) {
                if (!enabled() || cache.read(source, track) != null) return@withSubtitleFetch
                // Background reads must not trigger another episode resolve or interactive sign-in.
                val payload = OfflineSubtitleRecovery(source, null, userAgent, { null }, fetch).obtain(track)
                currentCoroutineContext().ensureActive()
                if (enabled()) cache.save(source, track, payload)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: SubtitleHttpError) {
            if (error.status == 429) return
        } catch (_: Exception) {
            // A missing language or a full cache must not prevent the rest from being tried.
        }
    }
}
