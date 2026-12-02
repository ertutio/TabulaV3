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
adb shell cmd package list packages | tr -d "\r" > "$results/packages-before-install.txt"
for package in com.tabula.v3.recyclebin.test com.tabula.v3.recyclebin.test.test com.tabula.fixturepublisher; do
    if grep -Fx "package:$package" "$results/packages-before-install.txt"; then
        echo "Expected a fresh emulator without $package" >&2
        exit 1
    fi
done
adb install "$apk"
adb install "$test_apk"
helper_apk=gallery-fixture-publisher/build/outputs/apk/debug/gallery-fixture-publisher-debug.apk
sha256sum "$helper_apk" > "$results/publisher-apk-sha256.txt"
adb install "$helper_apk"
adb logcat -c
if [[ "${GALLERY_PREFLIGHT_ONLY:-0}" == 1 ]]; then
    python3 tools/measure-gallery-entry.py "$GALLERY_ROWS" "$GALLERY_ROUNDS" "$results" --preflight-only
else
    python3 tools/measure-gallery-entry.py "$GALLERY_ROWS" "$GALLERY_ROUNDS" "$results"
fi
