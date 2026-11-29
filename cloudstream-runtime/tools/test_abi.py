"""Positive and negative bytecode controls for the SDK export comparison."""
from pathlib import Path
import hashlib
import json
import subprocess
import tempfile
import unittest
import zipfile
from check_abi import differences, exports, jdk_tool, verify_imports


class AbiTest(unittest.TestCase):
    def test_import_fingerprints_reject_tampering_and_path_escape(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "original.kt").write_bytes(b"original")
            entry = {"destination": "original.kt", "currentSha256": hashlib.sha256(b"original").hexdigest()}
            (root / "HOST-UPSTREAM.json").write_text('{"files": []}', encoding="utf-8")
            (root / "UPSTREAM.json").write_text(json.dumps({"files": [entry]}), encoding="utf-8")
            self.assertEqual(1, verify_imports(root))
            (root / "original.kt").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "fingerprint mismatch"):
                verify_imports(root)
            entry["destination"] = "../outside.kt"
            (root / "UPSTREAM.json").write_text(json.dumps({"files": [entry]}), encoding="utf-8")
            with self.assertRaises(ValueError):
                verify_imports(root)

    def test_private_changes_are_compatible_but_exported_changes_are_rejected(self):
        root = Path(__file__).resolve().parents[2]
        scratch = (root / "build/abi-check-tests").resolve()
        scratch.relative_to(root)
        scratch.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="control-", dir=scratch) as temporary:
            directory = Path(temporary).resolve()
            directory.relative_to(scratch)

            def fixture(name, body):
                target = directory / name
                target.mkdir()
                source = target / "Fixture.java"
                source.write_text("package com.lagradost.fixture; public class Fixture { " + body + " }", encoding="utf-8")
                subprocess.run([jdk_tool("javac"), "--release", "8", "-d", str(target), str(source)], check=True, capture_output=True)
                archive = target / "classes.jar"
                with zipfile.ZipFile(archive, "w") as jar:
                    for entry in target.rglob("*.class"):
                        jar.write(entry, entry.relative_to(target).as_posix())
                return exports(archive)

            baseline = fixture("baseline", "public int value(int input) { return input; } protected int hook() { return 1; } private int helper() { return 1; }")
            private_change = fixture("private", "private String helper() { return \"changed\"; } protected int hook() { return 2; } public int value(int input) { return input + 1; }")
            self.assertEqual({"missing": [], "changed": []}, differences(baseline, private_change))
            changed = fixture("return-type", "public long value(int input) { return input; }")
            self.assertEqual(["com.lagradost.fixture.Fixture"], differences(baseline, changed)["changed"])
            protected_change = fixture("protected", "public int value(int input) { return input; } protected long hook() { return 1; }")
            self.assertEqual(["com.lagradost.fixture.Fixture"], differences(baseline, protected_change)["changed"])
            self.assertEqual(["com.lagradost.fixture.Fixture"], differences(baseline, {})["missing"])


if __name__ == "__main__":
    unittest.main()
