# Video sources on Android and Android TV

Reviewed on 2026-12-25 against [2.0.0 Beta 1](https://github.com/anilifecommunity/android-and-tv/releases/tag/v2.0.0-beta.1) and the changes for [issue #245](https://github.com/anilifecommunity/android-and-tv/issues/245). Mobile and TV share the source catalogue. Anime films and OVAs stay in Anime. Movies & TV remains optional under **Settings → Content**.

## Built-in anime servers

[ProviderCatalog](../app/src/main/java/com/anilili/data/ProviderCatalog.kt) lists 43 server IDs before filters, up from 42 in Beta 1. These include related mirrors and a legacy entry. The list records how the app routes a request. It cannot establish how many independent servers will play a particular episode.

| Route | IDs | Selection constraints |
| --- | --- | --- |
| Miruro direct, selectable subtitles | `bee`, `sun`, `hop` | Availability depends on the episode and track. |
| Miruro direct, built-in subtitles | `pewe`, `ally`, `kiwi`, `moo`, `knob` | The picture includes captions. |
| Miruro direct, both variants | `bonk` | Each subtitle variant has its own availability. |
| Miruro embeds | `nun`, `bun`, `cog`, `twin`, `telli` | The first four follow `ally`, `bee`, `moo`, `bonk` respectively. The app retains `telli` for old selections and does not derive it from parent episodes. |
| Native provider routes | `anipm`, `anichan`, `zoko`, `rareanimes`, `anidbapp`, `animeheaven`, `xfdm`, `animeonsen`, `anikoto`, `allanime`, `animekai`, `anizone`, `animegg`, `anineko`, `2dhive`, `animedekho`, `toonhub`, `uniquestream` | [AnivexaClient](../app/src/main/java/com/anilili/data/remote/AnivexaClient.kt) checks catalogue coverage per title. `xfdm` appears as Lili. |
| Multi-audio or browser-assisted | `kaa`, `reanime`, `animepahe` | The first two support multiple audio tracks. ReAnime and AnimePahe can require WebView. |
| Language or origin filters | `kartoons`, `animeav1`, `rift`, `animekhor` | Hindi, Spanish and Arabic respectively for the first three. AnimeKhor covers Chinese titles and is skipped for other known origins. |
| Adult-only routes | `hanime`, `hentaihaven`, `hstream` | Hidden when the adult filter is on. |
| New archive route | `commons` | Ten early Japanese films matched by exact AniList ID. Original WebM only, with no dub or supplied subtitle tracks. |

One Pace (`onepace`) has its own title route outside the 43 selectable IDs. The app retains the old AniBD label for previous downloads.

[CommonsFilmProvider](../app/src/main/java/com/anilili/data/remote/CommonsFilmProvider.kt) maps the following films locally. The review checked AniList metadata, Commons public domain labels and HTTPS responses for all ten files. Each returned HTTP 200, WebM and byte-range support. On 2026-12-26, Namakura Gatana played on an Android 5.1.1 x86_64 emulator with the TV build and resumed with the mobile build on the same profile. The other nine films still need playback verification.

| AniList ID | Film | AniList ID | Film |
| --- | --- | --- | --- |
| 101429 | Katsudou Shashin | 6654 | Namakura Gatana, four-minute restoration |
| 7496 | Saiyuuki | 104422 | Burglars of Baghdad Castle |
| 7497 | A Ship of Oranges | 104547 | Monkey and the Crabs (1927) |
| 7498 | The Animal Olympics | 5873 | Taro’s Train |
| 5875 | Kobu-tori (1929) | 104423 | The Golden Flower |

## Installable video packages

The [official signed source catalogue](https://github.com/anilifecommunity/media-index/blob/main/extensions/sources/catalog.json) listed two reading packages and no video packages at review time. [Native defaults](../app/src/main/assets/extensions/native-defaults.json) pin one video package, ARTE 46. Automatic setup still respects existing removals, disabled sources and opt-outs.

Three [address shortcuts](../app/src/main/java/com/anilili/data/extensions/VideoRepositoryDirectory.kt) now expose ten anime, film and series packages including the existing ARTE default. For these ten listings we checked live catalogue metadata, the version in each archive manifest and the presence of `classes.dex`. These checks did not execute code or verify playback. Listings can change. Each package still requires its own review.

| Publisher | Package and version | Declared content | Language |
| --- | --- | --- | --- |
| [AnimesFHD](https://github.com/animesfhd/cloudstream-extensions/tree/610e19759d32a92f9c588063c978f26d6259ea7e) | AnimesFHD 2 | Anime series and films | Brazilian Portuguese |
| [CloudStream extensions](https://github.com/recloudstream/extensions/tree/cf16b3b45cda911a36ddca69f9acbe4763c6a4b1/InternetArchiveProvider) | InternetArchiveProvider 1 | Internet Archive films and video collections | English catalogue |
| [French replay TV](https://github.com/aslafy-z/cloudstream-plugins/releases/tag/catalog-stable) | ARTE 46 | Films and series | French |
| French replay TV | FranceTV 47, Novo19 50, RMCPlus 85, T18 55, TF1Plus 85, TV5MONDEPlus 49 | Films and series | French |
| French replay TV | M6Plus 85 | Series | French |

InternetArchiveProvider declares `Others` but returns movies, playlists and audio. The [registration adapter](../app/src/main/java/com/anilili/data/extensions/CloudStreamDiscovery.kt) recognizes the publisher's exact version 1 package and digest for movie support. Video results exclude audio. A collection that changes from a movie to a series at detail time still fails the app's identity check. The repository also lists Dailymotion, Invidious, Twitch and YouTube packages outside this review.

The [French replay publisher](https://github.com/aslafy-z/cloudstream-plugins#compatibility) currently specifies Android 6 or newer. AniLife's existing ARTE 46 pin declares API 22. Test that exact package separately on Android 5.1. Region, account, language and DRM requirements depend on each service and programme.

## Recover playback

Open **Sources → Streaming → Playback fallback** or **Settings → Servers → Playback fallback**. Each profile starts in Assisted mode. Automatic mode requires consent on that device because the search can share the current title with another provider.

| Mode | After the current stream fails |
| --- | --- |
| Assisted | Choose a provider, check the episode or film edition and select Resume or Start over. |
| Automatic | Try the exact alternative you confirmed earlier in this app session. If the match or tracks are uncertain, choose manually. |
| Disabled | Stay with the original provider. You can retry or return to the player. |

The setting applies to interruptions during playback. Initial catalog discovery, selecting a server manually and opening another episode remain separate actions. Built-in anime servers use the current episode catalog. Installed video extensions search another enabled extension of the same media kind. An installed extension does not become a built-in server.

For example, if episode 12 stops at 14:32, a confirmed switch can start at 14:32. Automatic mode requires matching audio and subtitle information. A provider that only reports “dub” cannot establish the spoken language. Confirmations stay in memory, are scoped to the profile and exact episode or film, and are ignored during private playback. Switching profiles or changing a package's configuration cannot reuse another profile's choice.

Built-in servers retain AniLife's existing anime history. Extension titles keep their own provider history and may appear separately in Continue Watching. A switch passes only the starting position to the new player. It does not transfer sign-in information or stream links. Disable cross-provider fallback to stop automatic searches without uninstalling providers.

## Review on phone or TV

1. Open **Sources → Repositories → Add native repository**. Choose a shortcut or enter a public HTTPS URL. Selecting a shortcut only fills the field.
2. Select **Review repository**, check the publisher URL, then choose **Add repository**. For an existing repository, open **Package lists** directly.
3. Choose **Refresh package list**. Compare the listing, language and declared version with the publisher. **Review package** starts a separate package review. Native code runs with the app's permissions, so only approve publishers you trust.
4. Check a film and a series on both form factors. Verify search, playback, captions, resume and Back navigation with touch and D-pad. Test a failed refresh and verify that existing packages, saved titles and progress survive. Keep private URLs and credentials out of reports.

The [metadata client](../app/src/main/java/com/anilili/data/extensions/NativeRepositoryMetadataClient.kt) handles one GitHub 302 for the French stable manifest and its exact package list. It accepts only the HTTPS release asset host and that repository's numeric path, keeps the original repository identity and applies the same size and DNS limits. Other metadata redirects remain blocked. [Regression tests](../app/src/test/java/com/anilili/data/extensions/NativeRepositoryMetadataClientTest.kt) use simulated responses.
