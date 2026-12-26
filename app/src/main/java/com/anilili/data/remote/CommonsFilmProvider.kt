package com.anilili.data.remote

import com.anilili.data.model.SourcesResult
import com.anilili.data.model.StreamItem

/** Early Japanese films indexed by AniList ID. No title searches or third-party requests during discovery. */
internal object CommonsFilmProvider {
    const val KEY = "commons"
    const val EDITION = "Original (no captions)"
    private const val BASE = "https://upload.wikimedia.org/wikipedia/commons/"

    private data class Film(val path: String, val width: Int, val height: Int)

    // Only reviewed public-domain originals from Wikimedia Commons. Keep the exact release, even for remakes.
    private val films = mapOf(
        101429 to Film("2/2d/Katsud%C5%8D_Shashin_%281907%29.webm", 320, 240),
        6654 to Film("b/bf/Kouichi_Jun%27ichi_-_Namakura_Gatana_%281917%29_-_4-minute_restored_version.webm", 1350, 1060),
        7496 to Film("2/29/The_Story_of_the_Monkey_King_%281926%29.webm", 852, 480),
        104422 to Film("1/14/Burglars_of_Baghdad_Castle_%281926%29.webm", 1280, 720),
        7497 to Film("6/62/A_Ship_of_Oranges_%281927%29.webm", 1280, 720),
        104547 to Film("6/64/Monkey_and_the_Crabs_%281927%29.webm", 640, 480),
        7498 to Film("3/36/The_Animal_Olympics_%281928%29.webm", 640, 480),
        5873 to Film("8/83/Tar%C3%B4-san_no_kisha_%281929%29.webm", 480, 360),
        5875 to Film("3/32/Kobu-tori_Jiisan_%281929%29.webm", 462, 360),
        104423 to Film("0/06/The_Golden_Flower_%281929%29.webm", 852, 480),
    )

    fun carries(anilistId: Int): Boolean = anilistId in films

    fun episodeAvailability(anilistId: Int): EpisodeAvailability =
        EpisodeAvailability.counts(sub = if (carries(anilistId)) 1 else 0, dub = 0)

    fun sources(request: NativeEpisodeRequest): SourcesResult {
        require(request.provider == KEY && request.episode == 1 && request.audio == "sub") {
            "Commons films only have an original version"
        }
        val film = requireNotNull(films[request.anilistId]) { "Film unavailable on Commons" }
        val stream = StreamItem(
            url = BASE + film.path,
            type = "webm",
            quality = null,
            audio = null,
            referer = null,
            isActive = true,
            width = film.width,
            height = film.height,
            // Use PlaybackService's OkHttp client with its legacy trust anchors on older Android.
            avoidCronet = true,
        )
        return SourcesResult(streams = listOf(stream), subtitles = emptyList(), skip = null, download = null)
    }
}
