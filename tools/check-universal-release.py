"""Size and identity guard for the unsigned, minified universal APK only."""
from pathlib import Path
import re
import sys
import zipfile

# V4.1.0 (3f460ffe), app-release-unsigned.apk, R8, four ABIs, stored .so files.
BASELINE_BYTES = 60_068_774
BUDGET_BYTES = BASELINE_BYTES + 1024 * 1024
ABIS = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}


def check(apk: Path, badging: str, source: str) -> None:
    code = re.search(r"^\s*versionCode\s*=\s*(\d+)\s*$", source, re.M)
    name = re.search(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', source, re.M)
    if not code or not name:
        raise ValueError("Could not resolve the selected source version")
    expected = f"package: name='com.tabula.v3' versionCode='{code[1]}' versionName='{name[1]}'"
    if not badging.startswith(expected):
        raise ValueError(f"Unexpected package or version, expected {expected}")
    size = apk.stat().st_size
    if int(code[1]) < 24:
        if size >= 35_000_000:
            raise ValueError("Exceeded historical APK size limit")
        return
    with zipfile.ZipFile(apk) as archive:
        libraries = [i for i in archive.infolist() if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        if {i.filename.split("/")[1] for i in libraries} != ABIS:
            raise ValueError("Expected the four-ABI universal APK")
        if any(i.compress_type != zipfile.ZIP_STORED for i in libraries):
            raise ValueError("Native library compression differs from the baseline")
        for entry in ("classes.dex", "resources.arsc"):
            if archive.getinfo(entry).compress_type != zipfile.ZIP_STORED:
                raise ValueError(f"Unexpected compression for {entry}")
        model = archive.getinfo("assets/ocr/chi_sim.traineddata")
        if not model.file_size or model.compress_type != zipfile.ZIP_DEFLATED:
            raise ValueError("Missing or repackaged offline OCR model")
    print(f"{name[1]} universal unsigned bytes={size} delta={size-BASELINE_BYTES:+d} limit={BUDGET_BYTES}")
    if size > BUDGET_BYTES:
        raise ValueError("Review the universal APK size increase against V4.1.0")


if __name__ == "__main__":
    check(Path(sys.argv[1]), Path(sys.argv[2]).read_text(), Path("app/build.gradle.kts").read_text())
