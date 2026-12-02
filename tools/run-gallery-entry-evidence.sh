#!/usr/bin/env bash
set -euo pipefail

results=gallery-evidence
mkdir -p "$results"
capture() {
    adb logcat -d -v threadtime > "$results/logcat.txt" 2>&1 || true
}
trap capture EXIT

git rev-parse HEAD > "$results/head.txt"
apk=app/build/outputs/apk/debug/app-debug.apk
sha256sum "$apk" > "$results/apk-sha256.txt"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK path is required}}
"$sdk/emulator/emulator" -version > "$results/emulator-version.txt" 2>&1
adb version > "$results/adb-version.txt"
adb install -r "$apk"
adb logcat -c
python3 tools/measure-gallery-entry.py "$GALLERY_ROWS" "$GALLERY_ROUNDS" "$results"
