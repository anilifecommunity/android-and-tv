import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile

from kotatsu_artifact_receipt import CONTRACT_CLASSES, receipt


class KotatsuArtifactReceiptTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.directory = self.root / "com.github.clquwu/kotatsu-parsers-redo/22e1c623c9/hash"
        self.directory.mkdir(parents=True)
        self.jar = self.directory / "kotatsu-parsers-redo-22e1c623c9.jar"
        self.pom = self.directory / "kotatsu-parsers-redo-22e1c623c9.pom"
        self.pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>com.github.clquwu</groupId>'
            '<artifactId>kotatsu-parsers-redo</artifactId><version>22e1c623c9</version></project>')
        self.upstream = {"coordinate": "com.github.clquwu:kotatsu-parsers-redo:22e1c623c9", "revision": "a" * 40}
        self.archive()

    def tearDown(self): self.temporary.cleanup()

    def archive(self, extra=None, major=61):
        with zipfile.ZipFile(self.jar, "w") as archive:
            for name in CONTRACT_CLASSES: archive.writestr(name, b"\xca\xfe\xba\xbe\0\0" + major.to_bytes(2, "big"))
            if extra is not None:
                entry = zipfile.ZipInfo("fixture-entry")
                entry.filename = extra  # Preserve unsafe raw names instead of Windows path normalization.
                archive.writestr(entry, b"fixture")

    def test_exact_bytes_are_recorded_without_treating_first_intake_as_reviewed(self):
        found = receipt(self.root, self.upstream)
        self.assertEqual(hashlib.sha256(self.jar.read_bytes()).hexdigest(), found["jar"]["sha256"])
        self.assertFalse(found["matchesReviewedBinary"])
        self.assertNotIn(str(self.root), str(found))
        pinned = {**self.upstream, "binaryArtifact": {"jarSha256": found["jar"]["sha256"], "pomSha256": found["pom"]["sha256"]}}
        self.assertTrue(receipt(self.root, pinned)["matchesReviewedBinary"])
        self.archive(extra="changed.class")
        with self.assertRaises(ValueError): receipt(self.root, pinned)

    def test_missing_ambiguous_and_wrong_coordinate_artifacts_fail_closed(self):
        with self.assertRaises(ValueError): receipt(self.root, {**self.upstream, "coordinate": "../escape:module:version"})
        duplicate = self.directory.parent / "second-hash" / self.jar.name
        duplicate.parent.mkdir()
        duplicate.write_bytes(self.jar.read_bytes())
        with self.assertRaises(ValueError): receipt(self.root, self.upstream)
        duplicate.unlink()
        self.pom.write_text('<project><groupId>wrong</groupId><artifactId>kotatsu-parsers-redo</artifactId><version>22e1c623c9</version></project>')
        with self.assertRaises(ValueError): receipt(self.root, self.upstream)
        self.pom.unlink()
        with self.assertRaises(ValueError): receipt(self.root, self.upstream)

    def test_unsafe_archive_and_unreviewed_class_boundary_are_rejected(self):
        for name in ("../outside", "/absolute", "bad\\name"):
            with self.subTest(name=name):
                self.archive(extra=name)
                with self.assertRaises(ValueError): receipt(self.root, self.upstream)
        self.archive(major=65)
        with self.assertRaises(ValueError): receipt(self.root, self.upstream)

    def test_unexpected_xml_entity_declarations_are_not_processed(self):
        self.pom.write_text('<!DOCTYPE x [<!ENTITY test "expanded">]><project/>')
        with self.assertRaises(ValueError): receipt(self.root, self.upstream)


if __name__ == "__main__": unittest.main()
