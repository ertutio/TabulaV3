import importlib.util
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile, ZIP_DEFLATED, ZIP_STORED


spec = importlib.util.spec_from_file_location("budget", Path(__file__).parents[1] / "check-universal-release.py")
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


class UniversalReleaseTest(unittest.TestCase):
    source = 'versionCode = 25\nversionName = "4.2.0"'
    badging = "package: name='com.tabula.v3' versionCode='25' versionName='4.2.0'"

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.apk = Path(folder.name) / "app-release-unsigned.apk"

    def write(self, abis=guard.ABIS, compression=ZIP_STORED):
        with ZipFile(self.apk, "w") as z:
            for abi in abis:
                z.writestr(f"lib/{abi}/libtest.so", b"dummy", compress_type=compression)
            z.writestr("classes.dex", b"dex")
            z.writestr("resources.arsc", b"arsc")
            z.writestr("assets/ocr/chi_sim.traineddata", b"model", compress_type=ZIP_DEFLATED)

    def test_identity(self):
        self.write()
        guard.check(self.apk, self.badging, self.source)
        with self.assertRaisesRegex(ValueError, "version"):
            guard.check(self.apk, self.badging.replace("4.2.0", "4.1.0"), self.source)

    def test_incompatible_packages_are_not_smaller_universal_builds(self):
        self.write(abis={"arm64-v8a"})
        with self.assertRaisesRegex(ValueError, "four-ABI"):
            guard.check(self.apk, self.badging, self.source)
        self.write(compression=ZIP_DEFLATED)
        with self.assertRaisesRegex(ValueError, "compression"):
            guard.check(self.apk, self.badging, self.source)

    def test_current_and_historical_limits(self):
        self.write()
        from unittest.mock import patch
        with patch.object(guard, "BUDGET_BYTES", self.apk.stat().st_size - 1):
            with self.assertRaisesRegex(ValueError, "increase"):
                guard.check(self.apk, self.badging, self.source)
        with self.apk.open("wb") as fp:
            fp.truncate(35_000_000)
        with self.assertRaisesRegex(ValueError, "historical"):
            guard.check(self.apk, self.badging.replace("25", "5"), self.source.replace("25", "5"))


if __name__ == "__main__":
    unittest.main()
