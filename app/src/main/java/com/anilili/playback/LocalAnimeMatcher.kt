package com.anilili.playback

import java.text.Normalizer

internal data class LocalAnimeCandidate(
    val id: Int,
    val title: String,
    val cover: String?,
    val aliases: List<String> = emptyList(),
    val year: Int? = null,
    val episodes: Int? = null,
    val movie: Boolean = false,
)

/** Android counterpart of desktop's AutoDetectMatcher and MediaAutoDetector. */
internal object LocalAnimeMatcher {
    private const val REVIEW = 0.55
    private const val AUTOMATIC = 0.82
    private const val MIN_LEAD = 0.08
    private const val NUMBER = """(\d{1,4}(?:\.\d{1,3})?)(?:v\d+)?"""
    private val extensions = setOf("mkv", "mp4", "m4v", "webm", "avi", "mov", "ts")
    private val unfinished = Regex("""(?i)\.(?:part|partial|tmp|temp|crdownload|download)\.""")
    private val explicitEpisode = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:s(\d{1,2})[\s._-]*)?e(?:p(?:isode)?)?[\s._-]*$NUMBER(?![a-z0-9])""",
    )
    private val numberedWithSubtitle = Regex("""(?i)(?:^|\s+-\s*)$NUMBER\s+-\s+.+$""")
    private val plainEpisode = Regex("""(?i)(?:^|[\s._-])$NUMBER$""")
    private val seasonMarker = Regex(
        """(?i)(?<![\p{L}\p{N}])(?:s(\d{1,2})|(?:season|part|cour)\s*(\d{1,2})|(\d{1,2})(?:st|nd|rd|th)\s+season|(II|III|IV)$)(?![\p{L}\p{N}])""",
    )
    private val year = Regex("""(?:^|\s+|[\[(])((?:19|20)\d{2})(?:[)\]]|$)""")
    private val folderEpisode = Regex("""(?i)(?:\s+-\s*|(?:^|\s+)(?:episode|ep|e)\s*)$NUMBER$""")
    private val separators = Regex("""_|(?<!\d)\.|\.(?!\d)""")
    private val tags = Regex("""(?i)\[[^]]*]|\([^)]*\)""")
    private val technical = Regex(
        """(?i)(?<![a-z0-9])(?:\d{3,4}p|\d{3,4}x\d{3,4}|4k|web[ .-]?dl|webrip|blu[ .-]?ray|bd(?:rip)?|dvd(?:rip)?|hdtv|remux|[xh]\.?26[45]|hevc|avc|av1|(?:10|8)[ .-]?bit|hi10p|aac|e?ac3|flac|opus|ddp|dts|dual[ .-]?audio|multi[ .-]?sub|dub|subs?|repack|uncensored|batch|complete)(?![a-z0-9])""",
    )
    private val spaces = Regex("""\s+""")
    private val punctuation = Regex("""[^\p{L}\p{N}]+""")
    private val accents = Regex("""[\p{Mn}'’\x60]""")

    fun isVideo(fileName: String): Boolean = fileName.length in 1..512 &&
        !fileName.startsWith('.') && !unfinished.containsMatchIn(fileName) &&
        fileName.substringAfterLast('.', "").lowercase() in extensions

    private data class Video(val title: String?, val episode: String?)

    fun episode(fileName: String): String? = video(fileName).episode

    fun seasonFromFile(fileName: String): Int? =
        explicitEpisode.find(fileName)?.groupValues?.get(1)?.toIntOrNull()

    fun titleFromFile(fileName: String): String? = video(fileName).title

    private fun video(fileName: String): Video {
        if (!isVideo(fileName)) return Video(null, null)
        val stem = fileName.substringBeforeLast('.')
        val explicit = explicitEpisode.find(stem)
        if (explicit != null) {
            val title = clean(stem.take(explicit.range.first)).takeIf { it.isNotEmpty() }
            val season = explicit.groupValues[1].toIntOrNull()
            val label = if (title != null && season != null && season > 1) "$title Season $season" else title
            return Video(label, number(explicit.groupValues[2]))
        }
        val cleaned = clean(stem)
        val match = numberedWithSubtitle.find(cleaned) ?: plainEpisode.find(cleaned)
        if (match != null) {
            val prefix = cleaned.take(match.range.first).trimEnd(' ', '-', '_', '.')
            val value = match.groupValues[1]
            // Only a marked episode can disambiguate a year or resolution from a count.
            if (value.toIntOrNull() !in 1900..2099 && value !in setOf("480", "720", "1080", "1440", "2160") &&
                !prefix.endsWith("season", true) && !prefix.endsWith("part", true) && !prefix.endsWith("cour", true)) {
                return Video(prefix.takeIf(String::isNotEmpty), number(value))
            }
        }
        return Video(cleaned.takeIf(String::isNotEmpty), null)
    }

    private fun number(raw: String): String? {
        val whole = raw.substringBefore('.').toInt()
        val fraction = raw.substringAfter('.', "").trimEnd('0')
        return when {
            fraction.isNotEmpty() -> "$whole.$fraction"
            whole > 0 -> whole.toString()
            else -> null
        }
    }

    private fun clean(raw: String): String {
        val stripped = tags.replace(raw) {
            when {
                year.matches(it.value) -> it.value
                seasonMarker.containsMatchIn(it.value) -> it.value.drop(1).dropLast(1)
                it.value.startsWith('[') || technical.containsMatchIn(it.value) -> " "
                else -> it.value
            }
        }
        return spaces.replace(separators.replace(technical.replace(stripped, " "), " "), " ")
            .trim(' ', '-', ':')
    }

    private data class Title(val text: String, val year: Int?, val season: Int?)

    private fun parse(raw: String, folder: Boolean = false): Title {
        if (raw.length > 512) return Title("", null, null)
        var title = clean(raw)
        if (folder) {
            val explicit = explicitEpisode.find(title)
            title = if (explicit != null) {
                val season = explicit.groupValues[1]
                title.take(explicit.range.first) + if (season.isEmpty()) "" else " Season $season"
            } else folderEpisode.replace(title, "")
            title = title.trim(' ', '-')
        }
        var date = year.find(title)?.takeUnless { it.value == title }
        if (date != null) title = title.replaceRange(date.range, " ").trim()
        val marker = seasonMarker.find(title)
        val season = marker?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)?.let {
            when (it.uppercase()) {
                "II" -> 2
                "III" -> 3
                "IV" -> 4
                else -> it.toIntOrNull()
            }
        }
        if (marker != null) {
            title = title.replaceRange(marker.range, " ").trim()
            // query() appends "Season N" after the year. Parsing that label again must
            // preserve the same year when a folder is normalized for lookup.
            if (date == null) {
                date = year.find(title)?.takeUnless { it.value == title }
                if (date != null) title = title.replaceRange(date.range, " ")
            }
        }
        return Title(spaces.replace(title, " ").trim(' ', '-', ':'), date?.groupValues?.get(1)?.toInt(), season)
    }

    fun query(name: String): String {
        val parsed = parse(name, folder = true)
        if (parsed.text.none(Char::isLetterOrDigit)) return ""
        return buildString {
            append(parsed.text)
            parsed.year?.let { append(" $it") }
            parsed.season?.takeIf { it > 1 }?.let { append(" Season $it") }
        }
    }

    fun rank(name: String, candidates: List<LocalAnimeCandidate>): List<LocalAnimeCandidate> {
        val folder = parse(name, folder = true)
        return candidates.asSequence().filter { it.id > 0 && it.title.isNotBlank() }
            .map { it to score(folder, it) }
            .filter { it.second >= REVIEW }
            .sortedByDescending { it.second }
            .distinctBy { it.first.id }
            .map { it.first }.toList()
    }

    fun automatic(name: String, ranked: List<LocalAnimeCandidate>): LocalAnimeCandidate? {
        val best = ranked.firstOrNull() ?: return null
        val folder = parse(name, folder = true)
        val lead = score(folder, best)
        if (lead < AUTOMATIC) return null
        val next = ranked.getOrNull(1) ?: return best
        return best.takeIf { lead - score(folder, next) >= MIN_LEAD }
    }

    private fun score(folder: Title, candidate: LocalAnimeCandidate): Double {
        val wanted = normalize(folder.text)
        if (wanted.isEmpty()) return 0.0
        val names = (listOf(candidate.title) + candidate.aliases.take(40)).map { parse(it) }
        val season = names.firstNotNullOfOrNull { it.season } ?: 1
        if (season != (folder.season ?: 1)) return 0.0
        val similarity = names.maxOf { similarity(wanted, normalize(it.text)) }
        val yearScore = when {
            folder.year == null -> 0.0
            candidate.year == folder.year -> 0.06
            candidate.year == null -> -0.10
            else -> -0.25
        }
        return (similarity + 0.05 + yearScore).coerceIn(0.0, 1.0)
    }

    private fun normalize(value: String): String {
        val text = Normalizer.normalize(value, Normalizer.Form.NFD).lowercase()
        return punctuation.replace(accents.replace(text, ""), " ").trim()
    }

    // Same token overlap and character edit-distance blend as the desktop matcher.
    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (b.isEmpty()) return 0.0
        val left = a.split(' ').toSet()
        val right = b.split(' ').toSet()
        val common = left.intersect(right).size
        if (common == 0) return 0.0
        val overlap = common.toDouble() / (left.size + right.size - common)
        val distances = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            var diagonal = distances[0]
            distances[0] = i + 1
            for (j in b.indices) {
                val previous = distances[j + 1]
                distances[j + 1] = minOf(previous + 1, distances[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
                diagonal = previous
            }
        }
        val edit = 1.0 - distances.last().toDouble() / maxOf(a.length, b.length)
        return 0.65 * overlap + 0.35 * edit
    }
}
