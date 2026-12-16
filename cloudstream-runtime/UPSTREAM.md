# CloudStream runtime source

The `upstream/` tree starts from the official CloudStream `v4.8.0` Git revision
`3796406e636356f556c16e04e1da4e37d6a19038`. `UPSTREAM.json` records every
imported file, original Git blob/SHA256, current SHA256 and any adaptation.
It includes the library's platform source/test sets and the pinned root build,
catalog, README and licence inputs. The upstream application is not imported.

Copyright and licence notices remain in the original files and
`upstream/LICENSE`. Do not infer a new licence grant from a local reference
checkout. Detailed third-party attribution and packaged legal notices remain
part of the integration audit.

Anilife's Android build configuration belongs beside this file. It must select
the Android/common source sets, retain plugin-required ecosystem namespaces and
record every API22 adaptation against the original hashes. The copied upstream
root build is reference input and must not load workstation credentials or
configuration. No runtime is enabled by copying this tree alone.

The Android target uses Kotlin 2.3.20, module name `library`, Java bytecode 8,
AGP 8.13.2 and minimum API 22. Kotlin's module name is part of the SDK's
exported JVM method names and must remain stable. The app uses Java bytecode 17.
The explicit dependency pins live in the root version catalog. Jackson 2.13.1
and Rhino 1.8.1 retain the upstream older-Android constraints. NiceHttp currently
resolves OkHttp 5.3.2; application compatibility must be checked with that actual
graph rather than forcing an older client underneath it.

The Kotlin Jackson module retains its 2.13.1 binary API. Core, annotations and
databind use maintained 2.18.12 security fixes. Android's build instrumentation
backports Jackson's Method/Constructor.getParameterCount calls to the equivalent
API1 getParameterTypes().length before D8/R8. Other method descriptors are
unchanged. The buildSrc test checks both bytecode removal and runtime counts;
packaged API22 execution still needs the separate static/native/tester gates.

`host/` contains the predecessor's plugin base and shared settings bridges.
`HOST-UPSTREAM.json` records their immutable Git objects and adaptations,
including serialized plugin context lifetime and restoration on cancellation.
These ecosystem class names remain unchanged for binary linking.
Repository installation, profile isolation and host initialization are owned by
the application's extension integration; adding this module does not enable them.

The Anilife adaptations are recorded with dates in `UPSTREAM.json`: API22 main
thread detection, owned WebView teardown/cancellation, TLS-error cancellation,
allocation-free default user agent, default-silent host logging and local episode
time-zone handling. Original authorship and licence notices are preserved.

Build and verify without a device:

```sh
./gradlew :cloudstream-runtime:assemble :cloudstream-runtime:testAndroidHostTest :cloudstream-runtime:lint --max-workers=2
python3 -m unittest discover -s cloudstream-runtime/tools -p 'test_*.py'
```

`abi/cloudstream-4.8.0.json` was generated from the unmodified pinned library
source compiled with Anilife's Android toolchain and module name `library`.
It is a source-build baseline, not an official upstream binary. Its archive hash
and revision are embedded in the snapshot. `tools/check_abi.py` checks public and
protected named SDK declarations, Kotlin default bridges and imported-file
fingerprints. It excludes compiler-private access bridges and anonymous classes.
The CI job extracts `classes.jar` from the actual AAR before checking it.
Rebuilding this baseline requires the original source bytes recorded in the
manifest; do not regenerate it from adapted sources to hide a compatibility break.

Host tests cover API22/35 lifecycle/TLS/logging and a network-free packaged `.cs3`
fixture's JVM settings/extractor contracts. JVM loading does not prove Android
Dex loading, ABI-specific native execution, minified installation or hardware
performance; those remain separate integration and tester gates.
