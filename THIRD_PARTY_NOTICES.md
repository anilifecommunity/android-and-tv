# Third-party notices

Anilife is distributed under the GNU General Public License, version 3, in
[LICENSE](LICENSE). Third-party components retain their own licences and original
copyright notices. This document does not claim ownership of third-party work.

## Received source runtimes

- **CloudStream source runtime:** received from
  [recloudstream/cloudstream](https://github.com/recloudstream/cloudstream),
  version 4.8.0, revision `3796406e636356f556c16e04e1da4e37d6a19038`. Its GNU GPL
  licence and original per-file notices are retained. Exact original and adapted
  file hashes are recorded in [cloudstream-runtime/UPSTREAM.json](cloudstream-runtime/UPSTREAM.json).
- **Comics source API and RxJava coroutine bridge:** derived from
  Mihon/Tachiyomi/Aniyomi APIs and the TachiyomiEH/SY bridge under Apache License
  2.0. Original source provenance, file hashes and adaptations are recorded in
  [mihon-runtime/UPSTREAM.json](mihon-runtime/UPSTREAM.json) and the app's extension
  provenance receipt. The complete Apache licence text is retained in
  [mihon-runtime/upstream/LICENSE-Apache-2.0.txt](mihon-runtime/upstream/LICENSE-Apache-2.0.txt).
- **HLS playlist parser portions:** Copyright (C) 2016 The Android Open Source
  Project, Apache License 2.0. The original header remains in the received
  `HlsPlaylistParser.kt` and is also bundled as `cloudstream-AOSP-NOTICE.txt`.
- **Levenshtein implementation:** Copyright (c) 2026 Konstantin Tskhovrebov, MIT
  License. Its complete original notice remains in `Levenshtein.kt` and is also
  bundled as `cloudstream-MIT-NOTICE.txt`.

## Native and compression components

- **QuickJS:** Copyright (c) 2017-2021 Fabrice Bellard and Copyright (c) 2017-2021
  Charlie Gordon, MIT License. Source version, archive, patches and file hashes
  are in `app/src/main/cpp/quickjs/UPSTREAM.json`; the original licence is bundled
  as `quickjs-MIT.txt`.
- **OkHttp compression integration and Android Zstandard wrapper:** Apache
  License 2.0, with original attribution in `compression-NOTICE.txt` and complete
  text in `compression-Apache-2.0.txt`.
- **Brotli decoder:** MIT License, including the original notice in
  `brotli-MIT.txt`.
- **Zstandard native source:** BSD 3-Clause License, including the original
  notice in `zstd-BSD-3-Clause.txt`. Its source identity is distinct from the
  Android wrapper/binary. Exact versions and source/notice hashes are recorded in
  [mihon-runtime/COMPRESSION.json](mihon-runtime/COMPRESSION.json).

## Other runtime dependencies

- **Kotatsu parser library:** GNU General Public License v3.0 as recorded by the upstream POM;
  original source repository [Kotatsu-Redo/kotatsu-parsers-redo](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo),
  exact revision `22e1c623c995cfd56781244a140965e70c968225`, dependency
  `com.github.clquwu:kotatsu-parsers-redo:22e1c623c9`. Original license bytes and intake
  identity are retained in `licenses/kotatsu-parsers/LICENSE` and `UPSTREAM.json`.
  The dependency source archive is included by the source-bundle workflow. This notice
  does not assert that every provider or Android version is supported.

- **Android Java API backport 2.0.3:** Google's `desugar_jdk_libs` is used for
  older Android versions, under GNU GPL version 2 with the Classpath Exception,
  subject to the original per-file notices. Its complete upstream `LICENSE`,
  `ASSEMBLY_EXCEPTION` and `THIRD_PARTY_README` are retained under
  [licenses/desugar_jdk_libs](licenses/desugar_jdk_libs) and bundled as
  `desugar-jdk-libs-LICENSE.txt`, `desugar-jdk-libs-ASSEMBLY_EXCEPTION.txt` and
  `desugar-jdk-libs-THIRD_PARTY_README.txt`. The upstream third-party README
  covers the source tree; it does not establish which of its components survive
  shrinking in each APK. The matching source archive includes the JDK 11 build
  recipe and version file at revision `d46075d0208bc8ddc0785b9df7b5db4bc011cbe9`.
- **Desugaring configuration and conversion support 2.0.3:** the Google Maven
  `desugar_jdk_libs_configuration` input declares BSD 3-Clause. Its JAR contains
  conversion helper classes as well as configuration. R8's original licence and
  authors notice are bundled as `desugar-configuration-BSD-3-Clause.txt` and
  `desugar-configuration-AUTHORS.txt`. Exact published input/POM digests and
  separate source/notice provenance are recorded in
  [licenses/desugar_jdk_libs/UPSTREAM.json](licenses/desugar_jdk_libs/UPSTREAM.json).
  This records reviewed materials, not a claim of a reproducible binary build.
- **NiceHttp 0.4.18:** Blatzar/NiceHttp, GNU GPL version 3. The full GPL text
  is included as `cloudstream-GPL-3.0.txt`; original source notices remain in
  its matching dependency source archive.
- **NewPipeExtractor v0.26.3:** TeamNewPipe/NewPipeExtractor, GNU GPL version 3
  or later. The full GPL text is included as `cloudstream-GPL-3.0.txt` and its
  original source notices remain in the matching source archive.
- **Rhino and rhino-engine 1.8.1:** Mozilla Public License 2.0, included as
  `rhino-MPL-2.0.txt`. The original `rhino-NOTICE.txt` also preserves the
  V8 contributors' BSD notice and Raffaello Giulietti's MIT notice. The
  separately published tools module is not included by this dependency choice.
- **NanoJSON**, TeamNewPipe revision
  `e9d656ddb49a412a5a0a5d5ef20ca7ef09549996`: Copyright 2011 The nanojson
  Authors, Apache License 2.0. The original common implementation header is
  included as `nanojson-NOTICE.txt`; the full Apache licence is included in
  `mihon-Apache-2.0.txt`. Exact source identity is retained in the dependency
  inventory.

The release's dependency source index identifies the selected source archives,
revisions and digests. An upstream archive's hash identifies source, not the
compiled binary. Other resolved dependencies retain the terms recorded in the
release CycloneDX inventory; this list does not relicense them.

## Font

**Inter:** Copyright (c) 2016 The Inter Project Authors
(https://github.com/rsms/inter), SIL Open Font License 1.1. The original notice
and full licence are bundled as `inter-OFL.txt`.

## Distribution and extension packages

The reviewed **ARTE v46** extension is published by **aslafy-z**, Copyright (c)
2026, under the MIT License. Its exact full licence is included as
`aslafy-z-cloudstream-plugins-MIT.txt`. The release default pins the separately
downloaded package bytes and its published source revision
`6996c125b2d5ec94e3d61809b0222660044d3f60` from
[aslafy-z/cloudstream-plugins](https://github.com/aslafy-z/cloudstream-plugins).
The package is not bundled into Anilife's APK. This selection does not approve
other packages or versions from that repository, or grant rights to media.

The APK includes this notice under `assets/legal/THIRD_PARTY_NOTICES.txt` and the
referenced licence texts under `assets/licenses/`. A source distribution retains
the runtime receipts, complete received source and original per-file notices.
The release CycloneDX inventory identifies additional dependency artifacts;
those dependencies retain their own licences.

Downloaded extension packages have their own publisher, source and licence
information. Installing a repository does not transfer its authorship or grant
Anilife ownership of its packages. The app's source and runtime notices do not
relicense third-party extensions or media.
