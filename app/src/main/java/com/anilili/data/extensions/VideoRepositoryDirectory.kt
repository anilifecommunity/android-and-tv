package com.anilili.data.extensions

internal class VideoRepositorySuggestion(val name: String, val description: String, val url: String)

private const val REPLAY_RELEASE = "https://github.com/aslafy-z/cloudstream-plugins/releases/download/catalog-stable"
internal const val REPLAY_MANIFEST = "$REPLAY_RELEASE/repo.json"
internal const val REPLAY_LIST = "$REPLAY_RELEASE/plugins.json"
internal const val CLOUDSTREAM_REPOSITORY = "https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json"

/** Address shortcuts only. Selecting one must not contact the publisher or approve packages. */
internal val videoRepositoryDirectory = listOf(
    VideoRepositorySuggestion(
        "AnimesFHD",
        "Anime and anime films · Brazilian Portuguese",
        "https://raw.githubusercontent.com/animesfhd/cloudstream-extensions/main/builds/repo.json",
    ),
    VideoRepositorySuggestion(
        "CloudStream extensions",
        "Internet Archive films · English catalogue · Choose InternetArchiveProvider",
        CLOUDSTREAM_REPOSITORY,
    ),
    VideoRepositorySuggestion(
        "French replay TV",
        "Films and series · French · Android 6+ · Region limits apply",
        REPLAY_MANIFEST,
    ),
)
