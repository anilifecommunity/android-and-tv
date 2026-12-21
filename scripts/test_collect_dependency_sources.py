import hashlib
import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

from collect_dependency_sources import checked_candidate, inspect, collect, require_release_coverage, SameOriginRedirect


class DependencySourceCollectionTest(unittest.TestCase):
    def test_backport_classpath_exception_still_requires_exact_reviewed_source(self):
        rows = json.loads(Path(__file__).with_name("dependency_source_candidates.json").read_text(encoding="utf-8"))["sources"]
        component = {"group": "com.android.tools", "name": "desugar_jdk_libs", "version": "2.0.3",
            "licenses": [{"expression": "GPL-2.0-only WITH Classpath-exception-2.0"}]}
        # A synthetic guard fixture, not evidence that Gradle resolved these inputs.
        bom = {"bomFormat": "CycloneDX", "metadata": {"component": {"bom-ref": "fixture"}}, "components": [component]}
        require_release_coverage(rows, bom)
        with self.assertRaisesRegex(ValueError, "missing reviewed source"):
            require_release_coverage([r for r in rows if r["repository"] != "google/desugar_jdk_libs"], bom)
        component["version"] = "2.0.4"
        with self.assertRaisesRegex(ValueError, "missing reviewed source"):
            require_release_coverage(rows, bom)

    def test_reviewed_pins_cover_the_observed_hosted_source_components(self):
        folder = Path(__file__).resolve().parent
        rows = json.loads((folder / "dependency_source_candidates.json").read_text(encoding="utf-8"))["sources"]
        observed = json.loads((folder / "fixtures/dependency-source-components-6e10037.json").read_text(encoding="utf-8"))
        self.assertEqual("6e1003702e0c3b22afd8f6cd8dcee253101841cb", observed["anilifeEvidence"]["sourceCommit"])
        require_release_coverage(rows, observed)
        nice = next(c for c in observed["components"] if c["name"] == "NiceHttp")
        nice["version"] = "unreviewed-next"
        with self.assertRaises(ValueError): require_release_coverage(rows, observed)

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.path = Path(self.temporary.name) / "source.tar.gz"
        self.row = dict(name="rhino-fixture-source.tar.gz", repository="mozilla/rhino", revision="a" * 40,
            coordinates=["fixture"], license="MPL-2.0", requiredFiles=["LICENSE.txt", "gradlew"], licenseFiles=["LICENSE.txt"])
        self.prefix = "rhino-" + "a" * 40

    def archive(self, extra=(), omit=()):
        with tarfile.open(self.path, "w:gz") as archive:
            for name, data in [("LICENSE.txt", b"Original licence notice\n"), ("gradlew", b"original build instructions\n"), (".gitmodules", b"upstream test submodule\n")]:
                if name in omit: continue
                member = tarfile.TarInfo(self.prefix + "/" + name); member.size = len(data)
                archive.addfile(member, io.BytesIO(data))
            for member, data in extra:
                member.size = len(data)
                archive.addfile(member, io.BytesIO(data) if member.isfile() else None)

    def test_exact_archive_records_original_notices_and_submodule_boundary_without_extracting(self):
        self.archive()
        report = inspect(self.path, self.row)
        self.assertEqual(3, report["files"])
        self.assertTrue(report["hasGitmodules"])
        self.assertEqual(hashlib.sha256(self.path.read_bytes()).hexdigest(), report["sha256"])
        self.assertEqual(hashlib.sha256(b"Original licence notice\n").hexdigest(), report["licenseEvidence"][0]["sha256"])
        self.assertFalse((self.path.parent / self.prefix).exists())

    def test_wrong_root_duplicate_noncanonical_and_traversal_paths_are_rejected(self):
        for name in ["elsewhere/file", self.prefix + "/LICENSE.txt", self.prefix + "/../escape", self.prefix + "/./alias", self.prefix + "/drive:file"]:
            with self.subTest(name=name):
                self.archive([(tarfile.TarInfo(name), b"fixture")])
                with self.assertRaises(ValueError): inspect(self.path, self.row)

    def test_missing_license_escape_links_devices_and_expansion_fail_closed(self):
        self.archive(omit=["LICENSE.txt"])
        with self.assertRaises(ValueError): inspect(self.path, self.row)
        for kind in [tarfile.SYMTYPE, tarfile.CHRTYPE, tarfile.LNKTYPE]:
            member = tarfile.TarInfo(self.prefix + "/unsafe"); member.type = kind; member.linkname = "../../outside"
            self.archive([(member, b"")])
            with self.assertRaises(ValueError): inspect(self.path, self.row)
        self.archive()
        with patch("collect_dependency_sources.MAX_EXPANDED", 1):
            with self.assertRaises(ValueError): inspect(self.path, self.row)

    def test_source_origins_and_revisions_are_fixed_without_following_redirects(self):
        self.assertEqual("https://codeload.github.com/mozilla/rhino/tar.gz/" + "a" * 40, checked_candidate(self.row))
        for key, value in [("repository", "attacker/source"), ("revision", "main"), ("name", "../source.tar.gz"), ("licenseFiles", ["../LICENSE"])]:
            with self.subTest(key=key):
                with self.assertRaises(ValueError): checked_candidate({**self.row, key: value})
        for target in ["https://evil.example/archive", "https://codeload.github.com/other"]:
            with self.assertRaises(ValueError): SameOriginRedirect().redirect_request(None, None, 302, None, None, target)

    def test_reviewed_source_bytes_and_resolved_copyleft_versions_cannot_drift(self):
        self.archive()
        report = inspect(self.path, self.row)
        row = {**self.row, "coordinates": ["org.mozilla:rhino:1.8.1"],
            "reviewedArchive": {"bytes": report["bytes"], "sha256": report["sha256"]}}
        inspect(self.path, row)
        with self.assertRaises(ValueError): inspect(self.path, {**row, "reviewedArchive": {**row["reviewedArchive"], "sha256": "b" * 64}})
        bom = {"bomFormat": "CycloneDX", "metadata": {"component": {"bom-ref": "app"}}, "components": [
            {"group": "org.mozilla", "name": "rhino", "version": "1.8.1", "licenses": [{"license": {"id": "MPL-2.0"}}]}]}
        require_release_coverage([row], bom)
        with self.assertRaises(ValueError): require_release_coverage([self.row], bom)
        bom["components"][0]["version"] = "1.8.2"
        with self.assertRaises(ValueError): require_release_coverage([row], bom)
        for name in ("GNU General Public License v3.0", "GNU Lesser General Public License", "Eclipse Public License"):
            bom["components"] = [{"group": "unreviewed", "name": "library", "version": "1", "licenses": [
                {"license": {"name": name}}]}]
            with self.assertRaises(ValueError): require_release_coverage([row], bom)

    def test_resolved_kotatsu_component_requires_its_exact_reviewed_source_candidate(self):
        rows = json.loads(Path(__file__).with_name("dependency_source_candidates.json").read_text(encoding="utf-8"))["sources"]
        selected = next(row for row in rows if row["repository"] == "Kotatsu-Redo/kotatsu-parsers-redo")
        self.assertEqual("22e1c623c995cfd56781244a140965e70c968225", selected["revision"])
        self.assertEqual("https://codeload.github.com/Kotatsu-Redo/kotatsu-parsers-redo/tar.gz/" + selected["revision"], checked_candidate(selected))
        bom = {"bomFormat": "CycloneDX", "metadata": {"component": {"bom-ref": "app"}}, "components": [
            {"group": "com.github.clquwu", "name": "kotatsu-parsers-redo", "version": "22e1c623c9",
             "licenses": [{"license": {"name": "GNU General Public License v3.0"}}]}]}
        require_release_coverage(rows, bom)
        with self.assertRaises(ValueError): require_release_coverage([row for row in rows if row is not selected], bom)
        bom["components"][0]["version"] = "unreviewed"
        with self.assertRaises(ValueError): require_release_coverage(rows, bom)

    def test_failed_or_oversized_download_removes_partial_without_overwriting_existing_files(self):
        directory = Path(self.temporary.name)
        reply = io.BytesIO(b"source bytes beyond a deliberately small bound")
        reply.url = checked_candidate(self.row)
        with patch("collect_dependency_sources.urllib.request.build_opener") as opener:
            opener.return_value.open.return_value = reply
            with patch("collect_dependency_sources.MAX_DOWNLOAD", 1):
                with self.assertRaises(ValueError): collect(self.row, directory)
        self.assertFalse((directory / (self.row["name"] + ".partial")).exists())
        target = directory / self.row["name"]; target.write_bytes(b"preserved")
        with self.assertRaises(ValueError): collect(self.row, directory)
        self.assertEqual(b"preserved", target.read_bytes())

    def test_external_test_corpus_declarations_remain_explicit_and_cannot_change_silently(self):
        member = tarfile.TarInfo(self.prefix + "/.gitmodules")
        self.archive([(member, b'[submodule "test262"]\npath = tests/test262\nurl = https://github.com/tc39/test262.git\n')], omit=[".gitmodules"])
        module = dict(path="tests/test262", repository="https://github.com/tc39/test262.git", revision="b" * 40)
        row = {**self.row, "submodules": [module]}
        self.assertTrue(inspect(self.path, row)["hasGitmodules"])
        with self.assertRaises(ValueError): inspect(self.path, {**row, "submodules": [{**module, "path": "different"}]})


if __name__ == "__main__":
    unittest.main()
