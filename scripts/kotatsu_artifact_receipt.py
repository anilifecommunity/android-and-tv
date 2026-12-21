"""Record the exact resolved parser bytes without executing or extracting provider classes."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import stat
import xml.etree.ElementTree as ET
import zipfile

CONTRACT_CLASSES = (
    "org/koitharu/kotatsu/parsers/MangaLoaderContext.class",
    "org/koitharu/kotatsu/parsers/core/ParsersBundleImpl.class",
)


def fingerprint(path: Path) -> dict:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return {"file": path.name, "bytes": path.stat().st_size, "sha256": digest.hexdigest()}


def receipt(cache: Path, upstream: dict) -> dict:
    coordinate = upstream["coordinate"]
    parts = coordinate.split(":")
    if (len(parts) != 3 or any(not re.fullmatch(r"[A-Za-z0-9_.-]+", value) for value in parts)
        or parts[:2] != ["com.github.clquwu", "kotatsu-parsers-redo"]
        or not re.fullmatch(r"[a-f0-9]{40}", upstream.get("revision", ""))):
        raise ValueError("Invalid parser intake coordinate or source pin")
    module = cache.resolve().joinpath(*parts)
    if not module.resolve().is_relative_to(cache.resolve()):
        raise ValueError("Parser cache escapes its root")
    def selected(suffix: str) -> Path:
        matches = list(module.glob(f"*/{parts[1]}-{parts[2]}.{suffix}"))
        if len(matches) != 1 or not matches[0].is_file() or not matches[0].resolve().is_relative_to(module.resolve()):
            raise ValueError("Expected one exact resolved parser " + suffix)
        return matches[0]
    jar, pom = selected("jar"), selected("pom")
    if not 100 <= jar.stat().st_size <= 128 * 1024 * 1024 or not 1 <= pom.stat().st_size <= 2 * 1024 * 1024:
        raise ValueError("Parser artifact size limit")
    raw = pom.read_bytes()
    if b"<!DOCTYPE" in raw.upper() or b"<!ENTITY" in raw.upper():
        raise ValueError("Unexpected parser POM entity declaration")
    root = ET.fromstring(raw)
    prefix = "{http://maven.apache.org/POM/4.0.0}" if root.tag.startswith("{") else ""
    if root.tag != prefix + "project":
        raise ValueError("Resolved parser metadata is not a Maven project")
    actual = [(root.findtext(prefix + field) or "").strip() for field in ("groupId", "artifactId", "version")]
    if actual != parts:
        raise ValueError("Resolved parser POM identity differs from its approved coordinate")
    with zipfile.ZipFile(jar) as archive:
        entries = archive.infolist()
        if len(entries) > 20000 or sum(entry.file_size for entry in entries) > 256 * 1024 * 1024:
            raise ValueError("Parser archive entry/expansion limit")
        names = set()
        for entry in entries:
            raw_name = entry.orig_filename
            path = PurePosixPath(raw_name)
            if (entry.filename in names or path.is_absolute() or ".." in path.parts or "\\" in raw_name
                or entry.file_size > 8 * 1024 * 1024 or stat.S_ISLNK(entry.external_attr >> 16)):
                raise ValueError("Unsafe or duplicate parser artifact entry")
            names.add(entry.filename)
        headers = {}
        for name in CONTRACT_CLASSES:
            if name not in names:
                raise ValueError("Resolved parser is missing a required contract class")
            with archive.open(name) as source:
                header = source.read(8)
            if len(header) != 8 or header[:4] != b"\xca\xfe\xba\xbe":
                raise ValueError("Parser contract class header is invalid")
            major = int.from_bytes(header[6:8], "big")
            if not 52 <= major <= 61:
                raise ValueError("Parser contract differs from the reviewed Java17 build boundary")
            headers[name] = major
    jar_data, pom_data = fingerprint(jar), fingerprint(pom)
    reviewed = upstream.get("binaryArtifact", {})
    matched = reviewed.get("jarSha256") == jar_data["sha256"] and reviewed.get("pomSha256") == pom_data["sha256"]
    if reviewed and not matched:
        raise ValueError("Resolved parser binary differs from the reviewed artifact hashes")
    return {"format": "anilife.kotatsu-artifact-receipt.v1", "coordinate": coordinate,
        "sourceRevision": upstream["revision"], "jar": jar_data, "pom": pom_data,
        "contractClassMajors": headers, "matchesReviewedBinary": matched,
        "qualification": "Artifact identity only; no provider execution, reproducible-build, Android API or device acceptance claim."}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--upstream", type=Path, default=Path(__file__).resolve().parents[1] / "licenses/kotatsu-parsers/UPSTREAM.json")
    parser.add_argument("--require-reviewed", action="store_true")
    args = parser.parse_args()
    result = receipt(args.cache_root, json.loads(args.upstream.read_text(encoding="utf-8")))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    if args.require_reviewed and not result["matchesReviewedBinary"]:
        raise ValueError("Parser artifact hashes need review before qualification")
    print(json.dumps(result, indent=2))
