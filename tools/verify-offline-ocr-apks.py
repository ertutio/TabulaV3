"""Check packaged candidate artifacts and compare normal Release contents."""
import hashlib
import os
import sys
from pathlib import Path
from zipfile import ZipFile

root = Path("offline-ocr-results")
gradle = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
libraries = {
    "com.microsoft.onnxruntime/onnxruntime-android/1.21.1/onnxruntime-android-1.21.1.aar":
        "30e594a4b9246fe3ca25768570e90f71e6d33ceb7b7dd72f92dcd7c267611d3f",
    "com.quickbirdstudios/opencv/4.5.3/opencv-4.5.3.aar":
        "a07523cb265b26a5d0c4fa01d925ca4855f5a181d70d2f5d99ec47fc4328826a",
}
models = {
    "det/inference.onnx": "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
    "rec/inference.onnx": "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
    "rec/inference.yml": "5dfeb2777f6d0db8177d8128a8acfcf6e6276dc4ac73ea3bf0dc06d6a5e85d8e",
}
def sha(content):
    return hashlib.sha256(content).hexdigest()

def contents(path):
    with ZipFile(path) as apk:
        return {entry: sha(apk.read(entry)) for entry in apk.namelist()}

normal, experimental_flag = map(contents, sys.argv[1:])
assert normal == experimental_flag, "Normal and experiment-flag Release APK entries differ"
baseline = contents(root / "A.apk")
candidate = contents(root / "B.apk")
for path, digest in models.items():
    entry = f"assets/ppocr-experiment/models/{path}"
    assert entry not in normal and entry not in baseline and candidate[entry] == digest
for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
    for name in ("libonnxruntime.so", "libonnxruntime4j_jni.so", "libopencv_java4.so"):
        entry = f"lib/{abi}/{name}"
        assert entry not in normal and entry not in baseline and entry in candidate
assert any(entry.startswith("assets/ppocr-experiment/licenses/") for entry in candidate)
lines = [f"Release APK has {len(normal)} identical ZIP entries with and without the experiment flag.",
         "PP-OCR models and ORT/OpenCV JNI entries verified for all four supported ABIs."]
for path, expected in libraries.items():
    coordinates, name = path.rsplit("/", 1)
    paths = list((gradle / "caches/modules-2/files-2.1" / coordinates).glob(f"*/{name}"))
    assert paths, (coordinates, name)
    for aar in paths:
        assert sha(aar.read_bytes()) == expected, aar
    lines.append(f"{expected}  {name}")
(root / "release-isolation.txt").write_text("\n".join(lines) + "\n")
print("\n".join(lines))
