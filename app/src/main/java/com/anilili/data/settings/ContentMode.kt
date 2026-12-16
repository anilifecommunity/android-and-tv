package com.anilili.data.settings

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef

internal enum class ContentMode(val storedValue: String, val kinds: Set<MediaKind>) {
    ANIME("anime", setOf(MediaKind.ANIME)),
    MOVIE_TV("movie_tv", setOf(MediaKind.MOVIE, MediaKind.TV)),
    COMICS("comics", setOf(MediaKind.MANGA, MediaKind.COMIC));

    fun matches(ref: MediaRef): Boolean = ref.kind in kinds

    companion object {
        fun fromStored(value: String?) = when (value) {
            "manga", "manhwa", "comics_webtoon" -> COMICS
            else -> entries.firstOrNull { it.storedValue == value } ?: ANIME
        }
    }
}

internal enum class ComicFormat { MANGA, MANHWA, MANHUA, WEBTOON, COMIC }

/** Optional navigation families are explicit per-profile choices; Anime is always available. */
internal data class ContentAvailability(val moviesAndTv: Boolean = false, val comics: Boolean = false) {
    fun allows(mode: ContentMode): Boolean = when (mode) {
        ContentMode.ANIME -> true
        ContentMode.MOVIE_TV -> moviesAndTv
        ContentMode.COMICS -> comics
    }
    val modes: List<ContentMode> get() = ContentMode.entries.filter(::allows)
    fun effective(selection: ContentSelection): ContentSelection = if (allows(selection.mode)) selection else ContentSelection()
}

internal data class ContentSelection(val mode: ContentMode = ContentMode.ANIME, val streamingKind: MediaKind? = null,
    val comicFormat: ComicFormat? = null) {
    init { require(streamingKind == null || streamingKind in setOf(MediaKind.MOVIE, MediaKind.TV)) }
    val kinds: Set<MediaKind> = if (mode == ContentMode.MOVIE_TV && streamingKind != null) setOf(streamingKind) else mode.kinds

    fun matches(ref: MediaRef) = ref.kind in kinds && mode.matches(ref) &&
        (mode != ContentMode.COMICS || comicFormat == null || ref.format.equals(comicFormat.name, ignoreCase = true) ||
            (comicFormat == ComicFormat.COMIC && ref.kind == MediaKind.COMIC && ref.format == null))

    companion object {
        fun fromStored(mode: String?, streaming: String?, format: String? = null): ContentSelection {
            val selected = ContentMode.fromStored(mode)
            return ContentSelection(selected,
                MediaKind.entries.firstOrNull { selected == ContentMode.MOVIE_TV && it.name == streaming && it in setOf(MediaKind.MOVIE, MediaKind.TV) },
                ComicFormat.entries.firstOrNull { mode == ContentMode.COMICS.storedValue && it.name == format })
        }
    }
}
