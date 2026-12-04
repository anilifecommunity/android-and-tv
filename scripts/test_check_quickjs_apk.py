import struct
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from check_quickjs_apk import JNI_METHODS, NOTICE, check_apk
from test_check_elf_alignment import elf64


class QuickJsApkTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.apk = Path(self.temporary.name) / "test.apk"
        self.text = "\n".join(".method public final native " + signature + "\n.end method" for signature in JNI_METHODS)
        self.text += "\n.method public final extractHtml([BZ)[B\n.end method"

    def archive(self, alignment=16384, machine=183, missing_abi=False, notice=True):
        library = bytearray(elf64(alignment))
        struct.pack_into("<H", library, 18, machine)
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("lib/arm64-v8a/libanilife_quickjs.so", library)
            if notice:
                archive.writestr("assets/licenses/quickjs-MIT.txt", NOTICE.read_bytes())
            if missing_abi:
                archive.writestr("lib/x86/libother.so", b"other")

    @patch("check_quickjs_apk.subprocess.run")
    def test_requires_definitions_not_just_names(self, run):
        self.archive()
        run.return_value = subprocess.CompletedProcess([], 0, self.text, "")
        self.assertEqual(1, check_apk(self.apk, "java", Path("analyzer.jar")))
        self.assertIn("-Dcom.android.sdklib.toolsdir=.", run.call_args.args[0])
        self.assertNotIn("shell", run.call_args.kwargs)
        run.return_value = subprocess.CompletedProcess([], 0, self.text.replace("native respond", "respond"), "")
        with self.assertRaisesRegex(ValueError, "missing native declaration"):
            check_apk(self.apk, "java", Path("analyzer.jar"))
        run.return_value = subprocess.CompletedProcess([], 0, self.text.replace("extractHtml([BZ)[B", "other([BZ)[B"), "")
        with self.assertRaisesRegex(ValueError, "missing HTML callback"):
            check_apk(self.apk, "java", Path("analyzer.jar"))
        run.return_value = subprocess.CompletedProcess([], 1, "Lcom/anilili/data/extensions/QuickJsNative;", "missing definition")
        with self.assertRaisesRegex(ValueError, "could not resolve"):
            check_apk(self.apk, "java", Path("analyzer.jar"))

    def test_all_packaged_abis_need_the_runtime(self):
        self.archive(missing_abi=True)
        with self.assertRaisesRegex(ValueError, "missing for x86"):
            check_apk(self.apk, "java", Path("analyzer.jar"))

    def test_machine_and_page_alignment_must_match(self):
        self.archive(alignment=4096)
        with self.assertRaisesRegex(ValueError, "alignment"):
            check_apk(self.apk, "java", Path("analyzer.jar"))
        self.archive(machine=62)
        with self.assertRaisesRegex(ValueError, "wrong QuickJS machine"):
            check_apk(self.apk, "java", Path("analyzer.jar"))

    def test_notice_must_ship_in_the_apk(self):
        self.archive(notice=False)
        with self.assertRaisesRegex(ValueError, "licence notice"):
            check_apk(self.apk, "java", Path("analyzer.jar"))


if __name__ == "__main__":
    unittest.main()
