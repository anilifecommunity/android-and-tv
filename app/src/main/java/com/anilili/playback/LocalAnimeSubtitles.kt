package com.anilili.playback

import java.util.Locale

/**
 * Index only siblings of the selected videos. Match the longest exact stem first so a track for
 * E01.5 or E010 never lands on E01. Neither filename nor provider path becomes a playback URL.
 */
internal class LocalAnimeSubtitles(videoNames: Collection<String>) {
    private val stems = videoNames.groupBy { it.substringBeforeLast('.').lowercase() }
    private val tracks = mutableMapOf<String, MutableList<ExportedSubtitle>>()

    fun forVideo(name: String): List<ExportedSubtitle> = tracks[name].orEmpty()

    fun add(name: String, size: Long?, uri: () -> String?) {
        if (name.length !in 1..512 || name.startsWith('.') || size == 0L || (size ?: 0) > MAX_SUBTITLE_BYTES) return
        val extension = name.substringAfterLast('.', "")
        if (extension.any { !it.isLetter() }) return
        // Use a synthetic name because '?' and '#' are legal document display-name characters.
        val mime = subtitleMimeTypeFor("track.$extension", null) ?: return
        val base = name.substringBeforeLast('.')
        var stem = base
        repeat(4) {
            val candidates = stems[stem.lowercase()]
            if (candidates != null) {
                val video = candidates.singleOrNull() ?: return
                val suffix = base.drop(stem.length).removePrefix(".")
                val tag = languageTag(suffix) ?: return
                val files = tracks.getOrPut(video) { mutableListOf() }
                if (files.size >= 32) return
                val source = uri() ?: return
                val label = suffix.ifBlank { "Local" } + " · " + extension.uppercase()
                files += ExportedSubtitle(source, label, tag, mime)
                return
            }
            if ('.' !in stem) return
            stem = stem.substringBeforeLast('.')
        }
    }

    private companion object {
        val modifiers = setOf("forced", "default", "sdh", "cc", "full", "signs", "songs", "sub", "subs", "und")
        val languages by lazy {
            buildMap<String, String> {
                for (code in Locale.getISOLanguages().filter { it.length == 2 }) {
                    val locale = Locale.forLanguageTag(code)
                    put(code, code)
                    put(locale.getDisplayLanguage(Locale.ENGLISH).lowercase(), code)
                    runCatching { locale.isO3Language }.getOrNull()?.takeIf { it.isNotBlank() }?.let { put(it, code) }
                }
            }
        }

        /** Also accept the numbered suffixes written by EpisodeExport, e.g. .en.1.vtt. */
        fun languageTag(suffix: String): String? {
            if (suffix.isEmpty()) return "und"
            val parts = suffix.lowercase().split('.')
            val first = parts.first().replace('_', '-')
            val language = when {
                first in modifiers -> "und"
                first in languages -> languages.getValue(first)
                '-' in first && first.substringBefore('-') in languages &&
                    first.substringAfter('-').split('-').all { it.length in 2..4 && it.all(Char::isLetterOrDigit) } -> {
                    val base = languages.getValue(first.substringBefore('-'))
                    Locale.forLanguageTag(base + first.substring(first.indexOf('-'))).toLanguageTag()
                }
                else -> return null
            }
            return language.takeIf {
                parts.drop(1).all { it in modifiers || (it.toIntOrNull() ?: 0) > 0 }
            }
        }
    }
}
