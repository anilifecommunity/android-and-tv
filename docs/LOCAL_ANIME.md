# Auto-detect local anime

Open **Downloads → Auto-detect → Choose folder**. Select the folder holding your anime or one show inside it. Android grants read access to that tree. A TV without a working folder picker offers **Browse TV folders**, which asks for video access and lists folders indexed by Android. If a USB drive is missing from that list, connect it and wait for the TV to index it. Only a system folder picker can read desktop metadata files.

Choose a folder dedicated to anime. Matching sends title queries and numeric anime IDs to AniList. Videos are read in place, so keep the drive connected. Linked episodes appear alongside normal downloads and are shared between the device’s local profiles. Playing an episode uses the active profile’s history and tracker settings. Scanning does not change anyone’s watch history or add anything to an AniList account.

## Organizing files

```text
Anime/
  saved.lib
  Cowboy Bebop/
    Cowboy Bebop - E1 - Asteroid Blues [Sub].mkv
    Cowboy Bebop - E1 - Asteroid Blues [Sub].en.srt
    Cowboy Bebop - E2 [Dub].mp4
    Resources/info.json
  Frieren/
    Season 2/
      S02E01.mkv
      S02E01.ja.ass
      S02E01.pt-BR.forced.vtt
  Example/
    01.mp4
    02.mp4
```

- Desktop's existing file names work. Numbered loose files with the show title also work. Use an episode number within the AniList season. A single unnumbered video can be episode 1 of a movie or one-episode title.
- Title matches include English, romaji and native names. Include a year to distinguish remakes. If a match is uncertain, open **Review**, pick a result or search for another title. **Skip this title** hides the group from later scans.
- Opening Downloads rechecks for new files after five minutes. **Scan again** checks immediately. A pass makes up to 25 distinct title searches and can look up 50 desktop IDs. Resolve or skip uncertain matches and scan again for remaining titles. Known matches can be reused offline.
- Removing a linked episode hides its link. **Restore skipped and removed videos** includes it on the next scan. **Disconnect folder** clears the index without touching videos. Selecting a new folder replaces the selected tree. App-owned MP4 exports and cache downloads retain their original removal behavior.
- An interrupted or unreadable listing should not erase the previous library. Very large collections should be split into smaller folders. Tree traversal stops at 2,000 videos, 10,000 directory entries, 512 directory reads or eight nested levels. TV fallback lists Android-indexed media only. Actual playback depends on device codecs.

## External subtitles

Put subtitle files beside the video and use the same name before the extension. For `E01.mkv`, use `E01.srt`, `E01.en.srt` or `E01.eng.ass`. The scanner also understands VTT, SSA and TTML (including XML). It links up to 32 tracks per video and skips empty files, known sizes over 8 MB and ambiguous names shared by multiple videos. Pick a track in the player. Adding or moving a subtitle requires **Scan again**. Removing links leaves subtitle files untouched.

For external tracks, prefer **Choose folder**. The fallback TV browser can link only subtitle files that Android indexes and permits the app to read. On some TVs, video access hides separate text files entirely. Embedded tracks still work where supported by the player.

## Subtitles saved while watching

With video caching enabled, opening an online episode can use extra data even with playback paused or captions off. AniLife saves complete subtitle files that the built-in player reads, then requests the other available files one at a time. Changing episodes or servers cancels the previous background pass. A single-episode or season download checks that cache first. The title ID, episode, provider, audio category, source variant, language and track label must match. A refreshed signed URL can still use the same track. The cache stores no provider URLs, request headers or account tokens. It has a seven-day lifetime, a 32 MB budget and a 512-track limit. Clearing the app cache leaves subtitles already saved in Downloads intact.

An explicit download requests uncached tracks even when video caching is off. If an XFDM episode is queued before its captions arrive, the downloader asks for the same borrowed tracks used by the watch screen. For a soft-sub server that returned no tracks, it tries to refresh that episode on the same server. Downloads preserve the provider's subtitle timing offset. It can retry a failed request and refresh expired links once per episode on the same provider. The refresh button beside a completed episode with missing subtitles retries the missing tracks without downloading the video again. MP4 export waits for subtitle work before saving the video and its companion files. Embedded HLS tracks continue through Media3.

A provider must supply a readable subtitle file or embedded track. A burned-in translation cannot be switched on or off. Playback caching does not collect manually attached files, generated translations or extension relay traffic.

## Desktop interoperability

No change to ordinary desktop downloads is required. Android reads the existing `Title - E<number> - Episode title [Sub|Dub].ext` convention, treats `saved.lib` and `Resources/info.json` as optional hints and validates candidate identities against AniList. The desktop fallback ID can be generated locally and may exceed Android’s integer range. Sidecars never provide a playback path or a URL to fetch.

Keep private collections separate from the folder you select. The scanner skips the default `Anime Collection` directory and visible `.anilife-collection` markers. A document provider can hide markers, and Android cannot inspect the ancestors of the selected tree. MediaStore may hide these markers.

## Maintainer checks

1. Select a folder with an empty subfolder, two episodes, a duplicate, and one unrelated title. Check the automatic match and the review list. Cancel a scan and confirm the existing index remains.
2. Restart offline and play an episode. Check seeking, Continue Watching, next episode and the dub filter. Remove a link and confirm the source file is still readable. Repeat with D-pad navigation.
3. Add a new episode and scan again. Unplug the drive, reconnect it, revoke access, reselect the folder and check that no duplicate rows appear. Confirm changing the selected folder leaves the download destination unchanged.
4. Put `E01.en.srt` and `E01.ja.ass` beside `E01.mp4`, rescan and switch tracks during offline playback. Verify `E010.en.srt` is not attached. Remove the linked episode and check all three original files remain.
5. Open an episode with captions off, allow the subtitle requests to finish, then download from the same server. Check offline captions after clearing the app cache. Repeat with another variant and confirm no cross-server or cross-variant match.
6. Run the mobile and TV debug unit-test tasks with `--tests "com.anilili.playback.LocalAnime*"`, `--tests "com.anilili.playback.*Subtitle*Test"` and `--tests "com.anilili.playback.OfflineEpisodesTest"` on each task.
