"""Inspect already-built debug APKs on the hosted Android runner, never release/signing keys."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


def inspect_debug_apks() -> None:
    form = os.environ["TESTER_FORM"]
    source = os.environ["GITHUB_SHA"]
    run_id = os.environ["GITHUB_RUN_ID"]
    if form not in {"mobile", "tv"} or not re.fullmatch(r"[a-f0-9]{40}", source) or not run_id.isdigit():
        raise ValueError("Invalid hosted tester context")
    root = Path.cwd().resolve()
    output = (root / "app" / "build" / "outputs" / "apk" / form / "debug").resolve()
    output.relative_to(root)
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.1"
    apks = sorted(output.glob("*.apk"))
    if not 1 <= len(apks) <= 5:
        raise ValueError("Unexpected debug APK set")
    entries = []
    for apk in apks:
        if apk.is_symlink() or not re.fullmatch(r"[A-Za-z0-9_.-]+\.apk", apk.name):
            raise ValueError("Unexpected debug APK path")
        badging = subprocess.check_output([str(tools / "aapt"), "dump", "badging", str(apk)], text=True)
        package = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']*)'", badging, re.MULTILINE)
        minimum = re.search(r"^sdkVersion:'([0-9]+)'", badging, re.MULTILINE)
        native = re.search(r"^native-code:(.*)$", badging, re.MULTILINE)
        if package is None or package[1] != "io.github.anilifecommunity.anilife.debug" or minimum is None or int(minimum[1]) != 22:
            raise ValueError("Debug package/API22 metadata mismatch")
        if native is None:
            raise ValueError("Native debug APK payload missing")
        abis = re.findall(r"'([^']+)'", native[1])
        if not abis or not set(abis) <= {"armeabi-v7a", "arm64-v8a", "x86", "x86_64"}:
            raise ValueError("Unexpected native debug ABI")
        verified = subprocess.check_output([str(tools / "apksigner"), "verify", "--verbose", "--print-certs", str(apk)], text=True)
        certificates = re.findall(r"Signer #[0-9]+ certificate SHA-256 digest: ([A-Fa-f0-9]{64})", verified)
        if len(certificates) != 1:
            raise ValueError("Unexpected debug signer set")
        digest = hashlib.sha256()
        with apk.open("rb") as contents:
            for block in iter(lambda: contents.read(1024 * 1024), b""):
                digest.update(block)
        entries.append({"file": apk.name, "bytes": apk.stat().st_size, "sha256": digest.hexdigest(), "package": package[1],
                        "versionCode": int(package[2]), "versionName": package[3], "minSdk": int(minimum[1]), "abis": abis,
                        "debugCertificateSha256": certificates[0].lower()})
    manifest = {"kind": "debug-tester", "releaseCandidate": False, "sourceSha": source, "runId": run_id, "form": form,
                "browserLink": "synthetic-debug-demo; no production native grant adapter", "apks": entries}
    (output / "tester-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Verified {len(entries)} {form} debug APKs; wrote public tester metadata")


if __name__ == "__main__":
    inspect_debug_apks()
