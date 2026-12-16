"""Compare named SDK JVM exports using the JDK class-file reader, without loading provider code."""
import json
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile


def jdk_tool(name):
    home = os.environ.get("JAVA_HOME")
    candidate = Path(home) / "bin" / (name + (".exe" if os.name == "nt" else "")) if home else None
    return str(candidate) if candidate and candidate.is_file() else shutil.which(name) or name


def exports(archive):
    with zipfile.ZipFile(archive) as jar:
        names = []
        for name in jar.namelist():
            if not name.startswith("com/lagradost/") or not name.endswith(".class"):
                continue
            stem = name[:-6]
            if any(part[:1].isdigit() or part == "WhenMappings" for part in stem.split("$")[1:]):
                continue
            names.append(stem.replace("/", "."))
        names.sort()
    result = {}
    for offset in range(0, len(names), 96):
        output = subprocess.run([jdk_tool("javap"), "-protected", "-s", "-classpath", str(archive),
                                 *names[offset:offset + 96]], check=True, capture_output=True, text=True, encoding="utf-8").stdout
        current = None
        members = []
        pending = None
        for line in output.splitlines():
            if not line.startswith(" ") and line.endswith("{"):
                match = re.search(r"\b(?:class|interface) ([^ <]+)", line)
                current = match.group(1) if match and line.startswith(("public ", "protected ")) else None
                if current:
                    members = []
                    result[current] = {"declaration": line, "members": members}
                pending = None
            elif current and line.startswith("  ") and line.strip().startswith(("public ", "protected ")):
                # Private implementation bridges are not SDK API; retain Kotlin $default bridges.
                pending = None if " access$" in line else line.strip()
            elif current and pending and line.strip().startswith("descriptor:"):
                members.append([pending, line.strip()])
                pending = None
            elif line == "}":
                current = None
    for value in result.values():
        value["members"] = sorted(value["members"])
    if not result:
        raise ValueError("No named SDK exports found")
    return result


def differences(before, after):
    return {"missing": sorted(before.keys() - after.keys()),
            "changed": sorted(name for name in before.keys() & after.keys() if before[name] != after[name])}


def verify_imports(root):
    root = Path(root).resolve()
    count = 0
    for name in ("UPSTREAM.json", "HOST-UPSTREAM.json"):
        for entry in json.loads((root / name).read_text(encoding="utf-8"))["files"]:
            path = (root / entry["destination"]).resolve()
            path.relative_to(root)
            if hashlib.sha256(path.read_bytes()).hexdigest() != entry["currentSha256"]:
                raise ValueError("Import fingerprint mismatch: " + entry["destination"])
            count += 1
    return count


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--write-baseline":
        archive = Path(sys.argv[2])
        Path(sys.argv[3]).write_text(json.dumps({
            "sourceRevision": "3796406e636356f556c16e04e1da4e37d6a19038",
            "description": "Unmodified imported SDK source, Anilife Android toolchain, Kotlin module library; not an official upstream binary",
            "archiveSha256": hashlib.sha256(archive.read_bytes()).hexdigest(),
            "exports": exports(archive),
        }, indent=2) + "\n", encoding="utf-8")
        raise SystemExit(0)
    if len(sys.argv) != 3:
        raise SystemExit("usage: check_abi.py BASELINE.json|ORIGINAL_CLASSES.jar CANDIDATE_CLASSES.jar")
    baseline = Path(sys.argv[1])
    before = json.loads(baseline.read_text(encoding="utf-8"))["exports"] if baseline.suffix == ".json" else exports(baseline)
    after = exports(sys.argv[2])
    diff = differences(before, after)
    count = verify_imports(Path(__file__).resolve().parents[1])
    print(json.dumps({**diff, "baselineClasses": len(before), "candidateClasses": len(after), "verifiedImports": count}, indent=2))
    raise SystemExit(bool(diff["missing"] or diff["changed"]))
