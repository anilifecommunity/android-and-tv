package com.anilili.playback

import com.anilili.data.library.AUTO_PROVIDER
import com.anilili.data.model.Media
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.util.concurrent.CancellationException

/** These records are device-local references. They never enter the Media3 or MP4 ownership stores. */
@Serializable
internal data class LinkedVideo(
    val group: String,
    val uri: String,
    val fileName: String,
    val bytes: Long,
    val episode: String,
    val category: String,
    val animeId: Int,
    val title: String,
    val cover: String?,
    val addedAt: Long,
    val total: Int?,
    val movie: Boolean,
    val subtitles: List<ExportedSubtitle> = emptyList(),
) {
    val id: String get() = EpisodeDownloads.idFor(animeId, category, episode)

    fun asOfflineFile() = ExportedEpisode(
        downloadId = id, uri = uri, fileName = fileName, sizeBytes = bytes, exportedAtMs = addedAt,
        metadata = EpisodeDownloadMetadata(
            anilistId = animeId, seriesTitle = title, episodeNumber = episode, artworkUrl = cover,
            provider = AUTO_PROVIDER, category = category, streamType = fileName.substringAfterLast('.', "mp4").lowercase(),
        ),
        linked = true, linkedEpisodeCount = total, subtitles = subtitles,
    )

    override fun toString() = "LinkedVideo($id)"
}

@Serializable
internal data class LocalAnimeIndex(
    val tree: String = "",
    val videos: List<LinkedVideo> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val ignored: Set<String> = emptySet(),
    val ownsGrant: Boolean = false,
) {
    fun without(ids: Set<String>): LocalAnimeIndex {
        val removed = videos.filter { it.id in ids }
        return copy(videos = videos - removed.toSet(), hidden = hidden + removed.map { it.uri })
    }

    override fun toString() = "LocalAnimeIndex(${videos.size} videos)"
}

internal data class FolderReview(val folder: LocalAnimeFolder, val matches: List<LocalAnimeCandidate>)
internal data class LocalAnimeResult(
    val index: LocalAnimeIndex,
    val reviews: List<FolderReview>,
    val skipped: Int,
    val unavailable: Int,
    val deferred: Int,
)

internal fun Media.localCandidate(): LocalAnimeCandidate? {
    if (id <= 0 || isAdult || title.preferred.isBlank()) return null
    return LocalAnimeCandidate(
        id, title.preferred, coverImage.best, listOfNotNull(title.english, title.romaji, title.native, title.userPreferred).distinct(),
        seasonYear ?: startDate?.year, episodes, format == "MOVIE",
    )
}

/** Resolve each show once. Never synthesize episode numbers for an unnumbered season. */
internal fun linkedVideos(
    folder: LocalAnimeFolder, anime: LocalAnimeCandidate, now: Long,
): List<LinkedVideo> = folder.videos.mapNotNull { file ->
    val number = file.episode ?: "1".takeIf { folder.videos.size == 1 && (anime.movie || anime.episodes == 1) }
        ?: return@mapNotNull null
    val value = number.toDoubleOrNull() ?: return@mapNotNull null
    if (!value.isFinite() || value <= 0 || (anime.episodes != null && anime.episodes > 0 && value > anime.episodes))
        return@mapNotNull null
    LinkedVideo(folder.key, file.uri, file.name, file.size.coerceAtLeast(0), number, file.category,
        anime.id, anime.title, anime.cover, now, anime.episodes, anime.movie, file.subtitles)
}

internal suspend fun matchLocalAnime(
    scan: LocalFolderScan,
    previous: LocalAnimeIndex,
    lookup: suspend (List<Int>) -> List<LocalAnimeCandidate>,
    search: suspend (String) -> List<LocalAnimeCandidate>,
    progress: (Int, Int) -> Unit,
    now: Long = System.currentTimeMillis(),
): LocalAnimeResult {
    val prior = previous.videos.groupBy { it.group }
    val byUri = previous.videos.associateBy { it.uri }
    val reviews = mutableListOf<FolderReview>()
    val output = linkedMapOf<String, LinkedVideo>()
    val seen = mutableSetOf<String>()
    var skipped = scan.skipped
    var unavailable = 0
    var deferred = 0
    var failures = 0
    suspend fun request(call: suspend () -> List<LocalAnimeCandidate>) = try {
        call()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    val hints = scan.folders.filter { it.key !in previous.ignored && it.key !in prior }
        .mapNotNull { it.hintedId?.takeIf { id -> id > 0 } }.distinct().take(50)
    val known = if (hints.isEmpty()) emptyMap() else request { lookup(hints) }.orEmpty().associateBy { it.id }
    val searches = mutableMapOf<String, List<LocalAnimeCandidate>?>()
    scan.folders.forEachIndexed { index, group ->
        currentCoroutineContext().ensureActive()
        progress(index + 1, scan.folders.size)
        if (group.key in previous.ignored) return@forEachIndexed
        val folder = group.copy(videos = group.videos.filterNot { it.uri in previous.hidden })
        if (folder.videos.isEmpty()) return@forEachIndexed
        // A remembered manual choice follows its folder, including newly added episodes.
        val old = prior[group.key]?.firstOrNull()
        val hint = known[group.hintedId]
        var chosen = old?.let { LocalAnimeCandidate(it.animeId, it.title, it.cover, episodes = it.total, movie = it.movie) }
            ?: hint?.let { LocalAnimeMatcher.automatic(group.name, listOf(it)) }
        if (chosen == null) {
            val query = LocalAnimeMatcher.query(group.name)
            if (query !in searches) {
                // The desktop scanner also bounds each pass. Existing matches and duplicate
                // searches are free. Don't spend a full timeout per title while offline.
                if (searches.size >= 25 || failures >= 2) {
                    deferred++
                    return@forEachIndexed
                }
                val found = if (query.isBlank()) emptyList() else request { search(query) }
                failures = if (found == null) failures + 1 else 0
                searches[query] = found
            }
            val candidates = searches[query]
            if (candidates == null) unavailable++
            val ranked = LocalAnimeMatcher.rank(group.name, candidates.orEmpty())
            chosen = LocalAnimeMatcher.automatic(group.name, ranked)
            if (chosen == null) {
                reviews += FolderReview(folder, ranked.take(8))
                return@forEachIndexed
            }
        }
        val files = linkedVideos(folder, chosen, now)
        skipped += folder.videos.size - files.size
        for (file in files) {
            if (file.id in output || !seen.add(file.uri)) {
                skipped++
                continue
            }
            output[file.id] = file.copy(addedAt = byUri[file.uri]?.addedAt ?: now)
        }
    }
    // Only a complete provider listing may retire missing files.
    if (scan.truncated) previous.videos.forEach { if (it.id !in output && it.uri !in seen) output[it.id] = it }
    return LocalAnimeResult(previous.copy(videos = output.values.toList()), reviews, skipped, unavailable, deferred)
}
