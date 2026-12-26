# Movies & TV on Android and Android TV

Enable **Movies & TV** in **Settings → Content**, switch modes and choose an installed, enabled video source. The movie filter applies to extension titles. Anime films in the AniList catalogue remain in Anime.

## What to try

| Area | What the viewer can do | What the source must provide |
| --- | --- | --- |
| Home | Resume a recent film or episode, or open the episode list after finishing an episode. The strip is hidden in private mode. | A current installation and the original saved title binding. The strip reads local history only. |
| Random pick | Use the dice on Home or the TV navigation bar to choose from Watchlist or My List. Pick again to skip the previous choice when alternatives exist. | No network requests until you open the suggested title. |
| Search | Choose up to four providers, search by title, filter Movies or TV, narrow by genre, sort by title or score, retry and load more per provider. | Search capability. Genres and scores appear only when supplied. Scores use provider values, which may have different scales. |
| Details | Check the synopsis, rating, cast, recommendations and library status. Pick the exact cut or episode, resume, start over or change watched status. | Availability, cuts, metadata and artwork come from the selected source. |
| Series | Pick a season, find episodes by title or number, reverse the order, and filter by watched or in-progress state. | Explicit episode and season numbering for automatic next-episode decisions. |
| My List | Use Watchlist, Watching, History, groups and custom lists. Sort by update, last watch or title. | Saved metadata works locally. Playback requires a matching source. |
| Releases | From Search or the TV Releases tab, check a page of saved titles. Browse past and upcoming dates and open a title. | Dated source units. Source failures and titles without dates are counted separately. |
| Player | Pick editions or episodes, change servers, use available audio, caption and quality controls, and edit My List. | The selected source must support each track or stream. Subtitle searches use a series’ actual season and episode and omit episode filters for films. |

## Identity and privacy

A search sends the title to the providers shown in the selector only after submission. It runs at most two provider calls at once and keeps up to 2,000 combined titles in memory. No cross-source title matching is used. Switching sources, accounts or profiles must never reuse another title’s progress. A release check reads at most ten saved titles at a time through the original provider for each one. It does not run in the background on a schedule.

The progress store uses the existing account, content kind, media key and unit ID. Marking unwatched resets that unit’s clock. Starting from the beginning changes the requested start position without deleting the previous position before playback opens. Private playback does not write new positions or offer in-player list changes. Nothing here uploads movie progress to an anime tracker.

## Boundaries

- Provider home feeds are handled separately in [#221](https://github.com/anilifecommunity/android-and-tv/pull/221). Configurable cross-provider recovery is in [#246](https://github.com/anilifecommunity/android-and-tv/pull/246).
- The extension player uses an authorized session and local relay. The anime downloader, Cast and external apps cannot reuse that temporary relay after the session closes. This change does not export stream addresses, headers, DRM data or private source locators.
- The current catalogue has no general contract for trailers, studio pages, intro or credits timestamps, or a complete release schedule. The calendar uses supplied dates. It does not infer a weekly release from a previous episode.
- AniList and MAL identifiers, season relations and tracker scores are specific to anime. Source-backed titles keep their own lists, progress and history.

## Regression checks

Run the movie policy, library, search, release and player tests on both debug variants, along with the source playback, unit navigation, video progress and cinema navigation tests. The device test in `MovieDetailsDeviceTest` uses synthetic title metadata and an intercepted play callback. It does not install an extension or verify a stream.

On a phone and a TV, check Back after opening a search result, D-pad focus through filters and the server picker, inactive and unavailable sources, a private session, a film with multiple cuts, and a series that crosses a season boundary. Verify that choosing a cut never auto-advances into another cut.
