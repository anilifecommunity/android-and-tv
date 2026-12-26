package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceResourceAuthority
import com.anilili.data.extensions.SourceVideoAudio
import com.anilili.data.extensions.SourceVideoSource
import com.anilili.data.model.Category
import com.anilili.data.model.MediaKind
import com.anilili.data.model.SourceVariant
import com.anilili.data.settings.DefaultQuality
import com.anilili.ui.watch.PlayerAudioChoice
import com.anilili.ui.watch.PlayerAudioSwitch
import com.anilili.ui.watch.PlayerNavigationLabels

internal val SourceMediaUnit.isMovieOrTv: Boolean
    get() = media.kind == MediaKind.MOVIE || media.kind == MediaKind.TV

internal fun moviePlayerSeason(season: Long?): String = when (season) {
    0L -> "Specials"
    null -> "Unassigned"
    else -> "Season $season"
}

/** Keep the source's numbering, including fractional episodes and non-first season premieres. */
internal fun moviePlayerTitle(unit: SourceMediaUnit, series: String? = null): String {
    if (!unit.isMovieOrTv) return unit.title
    val title = unit.title.takeUnless { it.equals("Untitled unit", true) || it.equals(series, true) }
    val episode = unit.ordinal?.let { "Episode $it" }
    if (unit.media.kind == MediaKind.MOVIE) {
        return title?.takeUnless { it.equals(episode, true) } ?: unit.scanlatorLabel ?: series ?: "Movie"
    }
    return listOfNotNull(unit.season?.let(::moviePlayerSeason), episode, title)
        .distinctBy { it.lowercase() }.joinToString(" · ").ifEmpty { series ?: unit.title }
}

/** Retained playback may outlive the catalogue that supplied its details. Only edit the exact title. */
internal fun moviePlayerLibraryItem(
    item: SourceMediaItem?,
    unit: SourceMediaUnit,
    authority: SourceResourceAuthority,
    accountProfile: String,
    privateSession: Boolean,
): SourceMediaItem? = item?.takeIf {
    !privateSession && unit.isMovieOrTv && it.ref.target == unit.media.target &&
        it.profileId == accountProfile && unit.profileId == accountProfile && authority.profileId == accountProfile &&
        authority.installation.active && it.configurationSha256 == authority.configurationSha256 &&
        unit.configurationSha256 == authority.configurationSha256
}

internal fun moviePlayerNavigation(unit: SourceMediaUnit, next: SourceMediaUnit?, privateSession: Boolean = false): PlayerNavigationLabels? =
    when (unit.media.kind) {
        MediaKind.MOVIE -> PlayerNavigationLabels("Editions", null, movie = true, privateSession = privateSession)
        MediaKind.TV -> PlayerNavigationLabels("Episodes", next?.let { moviePlayerTitle(it) },
            season = unit.season, privateSession = privateSession)
        else -> null
    }

/** Source headers, stream URLs and relay keys never belong in the server picker. */
internal fun moviePlayerSourceDetail(source: SourceVideoSource): String = listOfNotNull(
    source.quality?.takeIf { source.label != null && it != source.label },
    source.container.name,
    source.audioLanguage,
    when (source.audio) {
        SourceVideoAudio.SUB -> "Sub"
        SourceVideoAudio.DUB -> "Dub"
        SourceVideoAudio.RAW -> "Original"
        SourceVideoAudio.UNKNOWN -> null
    },
    when (val count = source.subtitles.size) {
        0 -> null
        1 -> "1 subtitle track"
        else -> "$count subtitle tracks"
    },
).joinToString(" · ")

internal data class MoviePlayerAudio(val switch: PlayerAudioSwitch, val otherIndex: Int)

/** Only explicit, playable alternatives are switchable. Other tracks remain in the normal audio menu. */
internal fun moviePlayerAudio(
    sources: List<SourceVideoSource>,
    selected: Int,
    quality: DefaultQuality,
): MoviePlayerAudio? {
    val current = sources.getOrNull(selected) ?: return null
    val target = when (current.audio) {
        SourceVideoAudio.SUB -> SourceVideoAudio.DUB
        SourceVideoAudio.DUB -> SourceVideoAudio.SUB
        else -> return null
    }
    val index = initialSourceVideo(sources, quality, preferDub = target == SourceVideoAudio.DUB)
        ?.takeIf { sources[it].audio == target } ?: return null
    fun choice(source: SourceVideoSource): PlayerAudioChoice {
        val provider = source.label ?: "this source"
        return if (source.audio == SourceVideoAudio.DUB) PlayerAudioChoice(Category.DUB, provider, SourceVariant.DUB)
        else PlayerAudioChoice(Category.SUB, provider, SourceVariant.GENERIC_SUB)
    }
    val selectedChoice = choice(current)
    val other = choice(sources[index])
    val choices = if (selectedChoice.category == Category.SUB) listOf(selectedChoice, other) else listOf(other, selectedChoice)
    return MoviePlayerAudio(PlayerAudioSwitch(choices, selectedChoice), index)
}
