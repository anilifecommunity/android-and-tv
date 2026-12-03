# Anilife QuickJS core

`upstream/` contains QuickJS 2026-06-04 with one allocator hardening patch.
`UPSTREAM.json` records the official archive URL, SHA-256, every original file
hash and the patch's original/adapted hashes. Its MIT
licence is also packaged at `assets/licenses/quickjs-MIT.txt`. Keep the complete
source snapshot and notices when updating the engine; document every patch.
Run `python scripts/native_sbom.py` from the repository root to verify them.

The Android build uses NDK 27.2.12479018 and CMake 3.22.1. Install those SDK
packages before building. ARMv7, ARM64, x86 and x86_64 libraries support the
universal APKs; only the two ARM splits are published for each form. The new
library's ELF LOAD segments use 16 KiB alignment. JNI names are retained explicitly
through R8. `scripts/check_quickjs_apk.py` checks the built APKs using the Android
SDK command-line tools, including the actual native method definitions.

Unit tests compile and execute this same C bridge through host JNI. They require a
full JDK 17, CMake and Ninja on PATH, plus GCC on Linux or `zig cc` on Windows.
Gradle passes its daemon JDK's JNI headers. Tests fail if the engine cannot load;
they do not substitute another JS engine or qualify an Android device.

The array-growth patch checks count growth, allocation byte multiplication and
allocator slack before narrowing. A native CTest calls the actual internal helper
with normal, negative and overflowing inputs, including the original one-byte
allocation reproducer. Host unit tasks require this test to pass. Patch metadata
also accompanies the original archive reference in the SBOM.

`QuickJsVm` belongs to one worker thread. Only `interrupt` can cross threads;
close and all other calls stay on the owner. Cancellation is sticky and retires
the VM. Script, wire, heap, stack, deadline, request and Promise-job limits bound
each operation. Source errors cross JNI as fixed reason codes, without source
text or credential-bearing exceptions.

Only the engine and an asynchronous JSON request primitive are linked. CLI,
`std`/`os`, module loading, filesystem, process and Java reflection bridges are
unavailable. `__anilifeHost` queues requests; this core performs no network or
account operations. The source-session controller must validate approved
capabilities and verified packages before exposing a broker or evaluating code.
Engine availability alone does not establish ecosystem compatibility.

CI compiles the native code under C/C++ CodeQL, runs real host JNI tests, verifies
the pin/notices, and inspects debug and minified APKs. Candidate and release SBOMs
include the native dependency and its original source archive reference/hash.
