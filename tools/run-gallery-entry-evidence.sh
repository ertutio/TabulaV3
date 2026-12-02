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
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
sha256sum "$apk" > "$results/apk-sha256.txt"
sha256sum "$test_apk" > "$results/preflight-apk-sha256.txt"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
emulator_revision=
if [[ -n "$sdk" && -r "$sdk/emulator/source.properties" ]]; then
    emulator_revision=$(sed -n 's/^Pkg\.Revision[[:space:]]*=[[:space:]]*//p' "$sdk/emulator/source.properties")
fi
printf 'Installed emulator package revision: %s\n' "${emulator_revision:-unknown}" > "$results/emulator-version.txt"
adb version > "$results/adb-version.txt"
adb install -r "$apk"
adb install -r "$test_apk"
adb logcat -c
python3 tools/measure-gallery-entry.py "$GALLERY_ROWS" "$GALLERY_ROUNDS" "$results"
