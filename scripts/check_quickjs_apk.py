#!/usr/bin/env python3
"""Check packaged native ABIs, alignment and actual retained JNI declarations."""

from __future__ import annotations

import argparse
import os
import re
import struct
import subprocess
import zipfile
from pathlib import Path

from check_elf_alignment import elf_load_alignments

JNI_METHODS = ("create(I)J", "begin(J[BI)V", "step(J)[B", "respond(JI[BZ)V", "interrupt(J)V", "memoryUsage(J)J", "dispose(J)V")
ELF_ABIS = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183), "x86": (1, 3), "x86_64": (2, 62)}
NOTICE = Path(__file__).resolve().parents[1] / "app/src/main/cpp/quickjs/upstream/LICENSE"


def check_apk(path: Path, java: str, analyzer: Path) -> int:
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        notice = "assets/licenses/quickjs-MIT.txt"
        if notice not in names or archive.read(notice) != NOTICE.read_bytes():
            raise ValueError(f"{path.name}: original QuickJS licence notice is missing or changed")
        abis = {name.split("/")[1] for name in names if name.startswith("lib/") and name.endswith(".so")}
        if not abis:
            raise ValueError(f"{path.name}: no packaged native ABIs")
        for abi in sorted(abis):
            name = f"lib/{abi}/libanilife_quickjs.so"
            if name not in names:
                raise ValueError(f"{path.name}: QuickJS missing for {abi}")
            data = archive.read(name)
            elf_class, alignments = elf_load_alignments(data)
            if data[5] != 1 or ELF_ABIS.get(abi) != (elf_class, struct.unpack_from("<H", data, 18)[0]):
                raise ValueError(f"{path.name}: wrong QuickJS machine for {abi}")
            if min(alignments) < 16384:
                raise ValueError(f"{path.name}: QuickJS LOAD alignment below 16 KiB for {abi}")
    # The SDK disassembler resolves class definitions, not just DEX string/type references.
    result = subprocess.run([java, f"-Dcom.android.sdklib.toolsdir={analyzer.parent.parent}",
        "-classpath", str(analyzer), "com.android.tools.apk.analyzer.ApkAnalyzerCli",
        "dex", "code", "--class", "com.anilili.data.extensions.QuickJsNative", str(path)],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
    if result.returncode != 0:
        raise ValueError(f"{path.name}: SDK could not resolve the retained JNI class")
    for signature in JNI_METHODS:
        if not re.search(r"(?m)^\.method[^\r\n]*\bnative\s+" + re.escape(signature) + r"\s*$", result.stdout):
            raise ValueError(f"{path.name}: missing native declaration {signature}")
    if not re.search(r"(?m)^\.method[^\r\n]*\bextractHtml\(\[BZ\)\[B\s*$", result.stdout):
        raise ValueError(f"{path.name}: missing HTML callback declaration")
    return len(abis)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", type=Path, nargs="+")
    args = parser.parse_args()
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        parser.error("Scope ANDROID_HOME to the installed SDK")
    analyzer = Path(sdk) / "cmdline-tools/latest/lib/apkanalyzer-classpath.jar"
    if not analyzer.is_file():
        parser.error("Android SDK command-line tools are required for DEX inspection")
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")) if java_home else "java"
    for path in args.apks:
        count = check_apk(path, java, analyzer)
        print(f"{path.name}: {count} native ABIs aligned; JNI declarations and HTML callback retained")


if __name__ == "__main__":
    main()
