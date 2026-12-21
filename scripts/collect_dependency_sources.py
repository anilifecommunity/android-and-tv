"""Collect immutable upstream source archives in hosted CI; never extract or execute source."""
from __future__ import annotations

import argparse
import configparser
import hashlib
import json
from pathlib import Path, PurePosixPath
import posixpath
import re
import tarfile
import urllib.parse
import urllib.request

MAX_DOWNLOAD = 512 * 1024 * 1024
MAX_EXPANDED = 2 * 1024 * 1024 * 1024
REPOSITORIES = {"TeamNewPipe/NewPipeExtractor", "mozilla/rhino", "Blatzar/NiceHttp", "google/desugar_jdk_libs", "Kotatsu-Redo/kotatsu-parsers-redo"}


def checked_candidate(row: dict) -> str:
    if (row.get("repository") not in REPOSITORIES or not re.fullmatch(r"[a-f0-9]{40}", row.get("revision", ""))
        or not re.fullmatch(r"[A-Za-z0-9._-]+-source\.tar\.gz", row.get("name", ""))
        or not row.get("requiredFiles") or not row.get("licenseFiles")):
        raise ValueError("Invalid reviewed source candidate")
    for path in row["requiredFiles"] + row["licenseFiles"]:
        if not path or PurePosixPath(path).is_absolute() or ".." in PurePosixPath(path).parts or "\\" in path:
            raise ValueError("Unsafe source candidate path")
    if "reviewedArchive" in row:
        pin = row["reviewedArchive"]
        if (type(pin.get("bytes")) is not int or not 1 <= pin["bytes"] <= MAX_DOWNLOAD
            or not re.fullmatch(r"[a-f0-9]{64}", pin.get("sha256", ""))):
            raise ValueError("Invalid reviewed source archive pin")
    for module in row.get("submodules", []):
        path = PurePosixPath(module.get("path", ""))
        if (not path.parts or path.is_absolute() or ".." in path.parts
            or not re.fullmatch(r"https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\.git", module.get("repository", ""))
            or not re.fullmatch(r"[a-f0-9]{40}", module.get("revision", ""))):
            raise ValueError("Invalid reviewed source submodule evidence")
    return "https://codeload.github.com/" + row["repository"] + "/tar.gz/" + row["revision"]


class SameOriginRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, reply, code, message, headers, target):
        url = urllib.parse.urlsplit(target)
        if url.scheme != "https" or url.netloc != "codeload.github.com" or url.query or url.fragment:
            raise ValueError("Unexpected upstream source redirect")
        raise ValueError("Source collection requires the exact immutable URL without redirects")


def inspect(path: Path, row: dict) -> dict:
    checked_candidate(row)
    prefix = row["repository"].split("/")[-1] + "-" + row["revision"]
    names = set(); regular = set(); total = 0; files = 0; licences = []; gitmodules = None
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            p = PurePosixPath(member.name)
            if (not p.parts or p.parts[0] != prefix or p.is_absolute() or ".." in p.parts or "\\" in member.name or ":" in member.name
                or member.name.rstrip("/") != p.as_posix()
                or member.name in names or not (member.isfile() or member.isdir() or member.issym())):
                raise ValueError("Unsafe or duplicate source archive entry")
            names.add(member.name)
            if len(names) > 100000:
                raise ValueError("Source archive entry limit")
            if member.issym():
                target = posixpath.normpath(str(p.parent / member.linkname))
                if PurePosixPath(member.linkname).is_absolute() or not target.startswith(prefix + "/") or "\\" in member.linkname:
                    raise ValueError("Source archive link escapes its root")
            if member.isfile():
                regular.add(member.name)
                files += 1; total += member.size
                if total > MAX_EXPANDED:
                    raise ValueError("Source archive expansion limit")
                relative = p.relative_to(prefix).as_posix()
                if relative == ".gitmodules":
                    if member.size > 32768:
                        raise ValueError("Source submodule metadata byte limit")
                    gitmodules = archive.extractfile(member).read().decode("utf-8")
                if relative in row["licenseFiles"]:
                    if not 1 <= member.size <= 1024 * 1024:
                        raise ValueError("Source licence notice byte limit")
                    data = archive.extractfile(member).read()
                    licences.append({"path": relative, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
    if not {prefix + "/" + name for name in row["requiredFiles"] + row["licenseFiles"]} <= regular:
        raise ValueError("Source archive lacks required build or licence files")
    if "submodules" in row:
        if gitmodules is None:
            raise ValueError("Reviewed source submodule metadata is missing")
        config = configparser.ConfigParser(interpolation=None)
        config.read_string(gitmodules)
        actual = {config[section]["path"]: config[section]["url"] for section in config.sections()}
        expected = {module["path"]: module["repository"] for module in row["submodules"]}
        if actual != expected:
            raise ValueError("Upstream source submodule declarations differ from review")
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while block := source.read(1024 * 1024):
            digest.update(block)
    actual = {"bytes": path.stat().st_size, "sha256": digest.hexdigest()}
    if "reviewedArchive" in row and row["reviewedArchive"] != actual:
        raise ValueError("Upstream source archive differs from its reviewed bytes")
    return {**row, "url": checked_candidate(row), **actual,
        "files": files, "expandedBytes": total, "licenseEvidence": licences,
        "hasGitmodules": prefix + "/.gitmodules" in names,
        "qualification": "Exact upstream commit archive; no source execution or reproducible-binary assertion. Submodules/external build dependencies require separate reconciliation."}


def collect(row: dict, output: Path) -> dict:
    url = checked_candidate(row)
    target = output / row["name"]
    temporary = output / (row["name"] + ".partial")
    if target.exists() or temporary.exists():
        raise ValueError("Source output already exists; use a fresh review directory")
    size = 0
    try:
        with urllib.request.build_opener(SameOriginRedirect()).open(url, timeout=60) as response, temporary.open("xb") as destination:
            if response.url != url:
                raise ValueError("Source archive origin changed")
            while block := response.read(1024 * 1024):
                size += len(block)
                if size > MAX_DOWNLOAD:
                    raise ValueError("Source download byte limit")
                destination.write(block)
        result = inspect(temporary, row)
        target.hardlink_to(temporary)
        return result
    finally:
        temporary.unlink(missing_ok=True)


def require_release_coverage(rows: list[dict], bom: dict) -> None:
    """Bind reviewed source bytes to known resolved copyleft components; app source is separate."""
    if bom.get("bomFormat") != "CycloneDX" or not bom.get("metadata", {}).get("component", {}).get("bom-ref"):
        raise ValueError("Source bundle needs the actual application CycloneDX inventory")
    covered = set()
    for row in rows:
        checked_candidate(row)
        if "reviewedArchive" not in row:
            raise ValueError("Release source archive has not been reviewed and pinned")
        coordinates = row.get("coordinates", [])
        if not 1 <= len(coordinates) <= 16 or any(not re.fullmatch(r"[A-Za-z0-9_.+-]+:[A-Za-z0-9_.+-]+:[A-Za-z0-9_.+-]+", c) for c in coordinates):
            raise ValueError("Invalid source component coordinates")
        covered.update(coordinates)
    for component in bom.get("components", []):
        terms = json.dumps(component.get("licenses", []), ensure_ascii=True).lower()
        if not re.search(r"gpl|gnu.*general public|mozilla public|mpl-|epl-|eclipse public|cddl|common (?:development and distribution|public) license", terms):
            continue
        if component.get("group") == "Anilife" and component.get("name") in ("cloudstream-runtime", "mihon-runtime"):
            continue  # Exact received source, build files and notices are in Anilife-source.tar.gz.
        coordinate = ":".join(str(component.get(k, "")) for k in ("group", "name", "version"))
        if coordinate not in covered:
            raise ValueError("Resolved copyleft component is missing reviewed source: " + coordinate)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("dependency-source-review"))
    parser.add_argument("--release", action="store_true", help="Require reviewed archive pins and resolved source coverage")
    parser.add_argument("--sbom", type=Path)
    args = parser.parse_args()
    pin = json.loads(Path(__file__).with_name("dependency_source_candidates.json").read_text(encoding="utf-8"))
    if pin.get("format") != "anilife.dependency-source-candidates.v1" or not 1 <= len(pin.get("sources", [])) <= 8:
        raise ValueError("Unexpected dependency source review manifest")
    if len({r["name"] for r in pin["sources"]}) != len(pin["sources"]):
        raise ValueError("Duplicate source archive outputs")
    if args.release != (args.sbom is not None):
        raise ValueError("Release source collection requires its exact resolved SBOM")
    if args.release:
        require_release_coverage(pin["sources"], json.loads(args.sbom.read_text(encoding="utf-8")))
    args.output.mkdir(parents=True, exist_ok=True)
    results = [collect(row, args.output) for row in pin["sources"]]
    inventory = {"format": pin["format"], "complete": True, "qualification": pin["qualification"], "sources": results}
    if args.release:
        inventory["format"] = "anilife.dependency-source-bundle.v1"
        inventory["qualification"] = "Reviewed source archives covering known resolved copyleft dependency components; exact app/received-runtime source is packaged separately. No executable package approval, external conformance corpus or reproducible-binary claim."
        inventory["resolvedBomSha256"] = hashlib.sha256(args.sbom.read_bytes()).hexdigest()
    (args.output / ("DEPENDENCY-SOURCES.json" if args.release else "inventory.json")).write_text(
        json.dumps(inventory, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(inventory, indent=2))
