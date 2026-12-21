"""Keep received runtime licence/attribution bytes in every APK without changing source notices."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path


COPIES = {
    "licenses/kotatsu-parsers-GPL-3.0.txt": "licenses/kotatsu-parsers/LICENSE",
    "legal/THIRD_PARTY_NOTICES.txt": "THIRD_PARTY_NOTICES.md",
    "licenses/anilife-GPL-3.0.txt": "LICENSE",
    "licenses/cloudstream-GPL-3.0.txt": "cloudstream-runtime/upstream/LICENSE",
    "licenses/mihon-Apache-2.0.txt": "mihon-runtime/upstream/LICENSE-Apache-2.0.txt",
    "licenses/aslafy-z-cloudstream-plugins-MIT.txt": "docs/licenses/aslafy-z-cloudstream-plugins-MIT.txt",
    "licenses/rhino-MPL-2.0.txt": "cloudstream-runtime/licenses/rhino-MPL-2.0.txt",
    "licenses/rhino-NOTICE.txt": "cloudstream-runtime/licenses/rhino-NOTICE.txt",
    "licenses/nanojson-NOTICE.txt": "cloudstream-runtime/licenses/nanojson-NOTICE.txt",
    "licenses/desugar-jdk-libs-LICENSE.txt": "licenses/desugar_jdk_libs/LICENSE",
    "licenses/desugar-jdk-libs-ASSEMBLY_EXCEPTION.txt": "licenses/desugar_jdk_libs/ASSEMBLY_EXCEPTION",
    "licenses/desugar-jdk-libs-THIRD_PARTY_README.txt": "licenses/desugar_jdk_libs/THIRD_PARTY_README",
    "licenses/desugar-configuration-BSD-3-Clause.txt": "licenses/desugar_jdk_libs/R8-LICENSE",
    "licenses/desugar-configuration-AUTHORS.txt": "licenses/desugar_jdk_libs/R8-AUTHORS",
}
PINNED_SOURCES = {
    "licenses/kotatsu-parsers/LICENSE": "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986",
    "cloudstream-runtime/licenses/rhino-MPL-2.0.txt": "ada0787f27b581e024972a18b51db92c8e8508d0f05017d104a1c70a61b59951",
    "cloudstream-runtime/licenses/rhino-NOTICE.txt": "31a77e21118d03bc44cce490e260c09c25818fd8d3632814cfe3a9a5c4b45c68",
    "cloudstream-runtime/licenses/nanojson-NOTICE.txt": "a6b1afb22a9431551114a965100b8b3b2e884794b1c138b86ff3d7347e282a88",
    "licenses/desugar_jdk_libs/LICENSE": "4b9abebc4338048a7c2dc184e9f800deb349366bdf28eb23c2677a77b4c87726",
    "licenses/desugar_jdk_libs/ASSEMBLY_EXCEPTION": "a44eb7b5caf5534c6ef536b21edb40b4d6babf91bf97d9d45596868618b2c6fb",
    "licenses/desugar_jdk_libs/THIRD_PARTY_README": "a2d90bf04c89f29040079418f8dfa99ebf5b392225a897617ee409a4611ab310",
    "licenses/desugar_jdk_libs/R8-LICENSE": "68834f116f8ff545f05d14753357b620748156d60ee36b26beab4cb3f317efe4",
    "licenses/desugar_jdk_libs/R8-AUTHORS": "7787689bea856ee0c53982cb14876454290b1fdec88f3e2dfae28c9bd7b1d881",
}
HEADERS = {
    "licenses/cloudstream-AOSP-NOTICE.txt": "cloudstream-runtime/upstream/library/src/commonMain/kotlin/com/lagradost/cloudstream3/utils/HlsPlaylistParser.kt",
    "licenses/cloudstream-MIT-NOTICE.txt": "cloudstream-runtime/upstream/library/src/commonMain/kotlin/com/lagradost/cloudstream3/utils/Levenshtein.kt",
}


def expected_notices(project: Path) -> dict[str, bytes]:
    for source, digest in PINNED_SOURCES.items():
        if hashlib.sha256((project / source).read_bytes()).hexdigest() != digest:
            raise ValueError("Received dependency notice differs from reviewed upstream bytes")
    result = {target: (project / source).read_bytes() for target, source in COPIES.items()}
    for target, source in HEADERS.items():
        data = (project / source).read_bytes()
        if not data.startswith((b"/*\n", b"/*\r\n", b"/**\n", b"/**\r\n")):
            raise ValueError("Received source licence header is missing")
        end = data.index(b"*/") + 2
        # Copy the original comment bytes, including its exact line endings and attribution.
        result[target] = data[:end] + (b"\r\n" if b"\r\n" in data[:end] else b"\n")
    if any(not data for data in result.values()):
        raise ValueError("Received source licence notice is empty")
    return result


def verify_notices(project: Path) -> dict[str, bytes]:
    expected = expected_notices(project)
    for target, data in expected.items():
        if (project / "app/src/main/assets" / target).read_bytes() != data:
            raise ValueError("APK source licence notice differs from original: " + target)
    return expected


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sync", action="store_true", help="Copy exact source notices into app assets")
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[1]
    if args.sync:
        for target, data in expected_notices(project).items():
            asset = project / "app/src/main/assets" / target
            asset.parent.mkdir(parents=True, exist_ok=True)
            asset.write_bytes(data)
    print(f"Verified {len(verify_notices(project))} received-source notice assets")


if __name__ == "__main__":
    main()
