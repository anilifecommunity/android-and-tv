# Auto-detect local anime

Open **Downloads → Auto-detect → Choose folder**. Select the folder holding your anime or one show inside it. Android grants read access to that tree. A TV without a working folder picker offers **Browse TV folders**, which asks for video access and lists folders indexed by Android. If a USB drive is missing from that list, connect it and wait for the TV to index it. Only a system folder picker can read desktop metadata files.

Choose a folder dedicated to anime. Matching sends title queries and numeric anime IDs to AniList. Videos are read in place, so keep the drive connected. Linked episodes appear alongside normal downloads and are shared between the device’s local profiles. Playing an episode uses the active profile’s history and tracker settings. Scanning does not change anyone’s watch history or add anything to an AniList account.

## Organizing files

```text
Anime/
  saved.lib
  Cowboy Bebop/
    Cowboy Bebop - E1 - Asteroid Blues [Sub].mkv
    Cowboy Bebop - E2 [Dub].mp4
    Resources/info.json
  Frieren/
    Season 2/
      S02E01.mkv
  Example/
    01.mp4
    02.mp4
```

- Desktop's existing file names work. Numbered loose files with the show title also work. Use an episode number within the AniList season. A single unnumbered video can be episode 1 of a movie or one-episode title.
- Title matches include English, romaji and native names. Include a year to distinguish remakes. If a match is uncertain, open **Review**, pick a result or search for another title. **Skip this title** hides the group from later scans.
- Opening Downloads rechecks for new files after five minutes. **Scan again** checks immediately. A pass makes up to 25 distinct title searches and can look up 50 desktop IDs. Resolve or skip uncertain matches and scan again for remaining titles. Known matches can be reused offline.
- Removing a linked episode hides its link. **Restore skipped and removed videos** includes it on the next scan. **Disconnect folder** clears the index without touching videos. Selecting a new folder replaces the selected tree. App-owned MP4 exports and cache downloads retain their original removal behavior.
- An interrupted or unreadable listing should not erase the previous library. Very large collections should be split into smaller folders. Tree traversal stops at 2,000 videos, 10,000 directory entries, 512 directory reads or eight nested levels. TV fallback lists Android-indexed media only. Actual playback depends on device codecs.

## Desktop interoperability

No change to ordinary desktop downloads is required. Android reads the existing `Title - E<number> - Episode title [Sub|Dub].ext` convention, treats `saved.lib` and `Resources/info.json` as optional hints and validates candidate identities against AniList. The desktop fallback ID can be generated locally and may exceed Android’s integer range. Sidecars never provide a playback path or a URL to fetch.

Keep private collections separate from the folder you select. The scanner skips the default `Anime Collection` directory and visible `.anilife-collection` markers. A document provider can hide markers, and Android cannot inspect the ancestors of the selected tree. MediaStore exposes only indexed video rows.

## Maintainer checks

1. Select a folder with an empty subfolder, two episodes, a duplicate, and one unrelated title. Check the automatic match and the review list. Cancel a scan and confirm the existing index remains.
2. Restart offline and play an episode. Check seeking, Continue Watching, next episode and the dub filter. Remove a link and confirm the source file is still readable. Repeat with D-pad navigation.
3. Add a new episode and scan again. Unplug the drive, reconnect it, revoke access, reselect the folder and check that no duplicate rows appear. Confirm changing the selected folder leaves the download destination unchanged.
4. Run the mobile and TV debug unit-test tasks with `--tests "com.anilili.playback.LocalAnime*"` and `--tests "com.anilili.playback.OfflineEpisodesTest"` on each task.
