import copy
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from native_sbom import enrich, verify_source


class NativeSbomTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.project = Path(self.temporary.name)
        self.directory = self.project / "app/src/main/cpp/quickjs"
        source = self.directory / "upstream"
        source.mkdir(parents=True)
        (source / "VERSION").write_text("2026-06-04\n")
        (source / "LICENSE").write_text("test MIT notice\n")
        self.pin = {"name": "QuickJS", "version": "2026-06-04", "license": "MIT", "patches": [],
            "sourceUrl": "https://bellard.org/quickjs/quickjs-2026-06-04.tar.xz", "sourceSha256": "a" * 64,
            "files": [{"path": file.name, "sha256": hashlib.sha256(file.read_bytes()).hexdigest()} for file in sorted(source.iterdir())]}
        self.save()
        asset = self.project / "app/src/main/assets/licenses/quickjs-MIT.txt"
        asset.parent.mkdir(parents=True)
        asset.write_bytes((source / "LICENSE").read_bytes())

    def save(self):
        (self.directory / "UPSTREAM.json").write_text(json.dumps(self.pin))

    def test_preserves_graph_and_enrichment_is_idempotent(self):
        verify_source(self.project)
        bom = {"bomFormat": "CycloneDX", "specVersion": "1.6", "metadata": {"component": {"bom-ref": "app"}},
            "components": [{"type": "library", "bom-ref": "existing", "name": "Existing"}],
            "dependencies": [{"ref": "app", "dependsOn": ["existing"]}]}
        enrich(bom, self.pin)
        first = copy.deepcopy(bom)
        enrich(bom, self.pin)
        self.assertEqual(first, bom)
        native = bom["components"][-1]
        self.assertEqual("MIT", native["licenses"][0]["license"]["id"])
        self.assertEqual(self.pin["sourceSha256"], native["externalReferences"][0]["hashes"][0]["content"])
        self.assertNotIn("hashes", native, "source archive hash must not pretend to identify the built binary")
        self.assertEqual(["existing", native["bom-ref"]], bom["dependencies"][0]["dependsOn"])

    def test_missing_identity_and_conflicting_component_fail(self):
        with self.assertRaises(ValueError):
            enrich({"bomFormat": "CycloneDX", "metadata": {}}, self.pin)
        with self.assertRaises(ValueError):
            enrich({"bomFormat": "CycloneDX", "metadata": {"component": {"bom-ref": "app"}},
                "components": [{"bom-ref": "pkg:generic/quickjs@2026-06-04", "license": "wrong"}]}, self.pin)

    def test_changed_extra_source_and_notice_are_rejected(self):
        source = self.directory / "upstream"
        (source / "extra.c").write_text("unexpected")
        with self.assertRaises(ValueError):
            verify_source(self.project)
        (source / "extra.c").unlink()
        (source / "VERSION").write_text("different")
        with self.assertRaises(ValueError):
            verify_source(self.project)
        (source / "VERSION").write_text("2026-06-04\n")
        (self.project / "app/src/main/assets/licenses/quickjs-MIT.txt").write_text("missing notice")
        with self.assertRaises(ValueError):
            verify_source(self.project)

    def test_source_path_cannot_escape_the_pin(self):
        self.pin["files"][0]["path"] = "../../outside.c"
        self.save()
        with self.assertRaises(ValueError):
            verify_source(self.project)

    def test_patch_requires_original_and_adapted_hashes_and_enters_bom(self):
        version = self.directory / "upstream/VERSION"
        original = hashlib.sha256(version.read_bytes()).hexdigest()
        version.write_bytes(b"2026-06-04\n\n")
        patch = {"path": "VERSION", "originalSha256": original,
            "sha256": hashlib.sha256(version.read_bytes()).hexdigest(), "reason": "test patch"}
        self.pin["patches"] = [patch]
        self.save()
        verify_source(self.project)
        bom = {"bomFormat": "CycloneDX", "metadata": {"component": {"bom-ref": "app"}}}
        enrich(bom, self.pin)
        self.assertEqual([patch], json.loads(bom["components"][0]["properties"][0]["value"]))
        for broken in (dict(patch, originalSha256="a" * 64), dict(patch, sha256="a" * 64),
            dict(patch, path="missing.c")):
            self.pin["patches"] = [broken]
            self.save()
            with self.assertRaises(ValueError):
                verify_source(self.project)
        self.pin["patches"] = [patch, patch]
        self.save()
        with self.assertRaises(ValueError):
            verify_source(self.project)


if __name__ == "__main__":
    unittest.main()
