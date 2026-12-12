#!/usr/bin/env bash
# Only run against an isolated CI emulator. Keep the UI evidence even on failure.
set -euo pipefail
app=com.tabula.v3.recyclebin.test
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
test -z "$(adb shell pm path "$app")"
mkdir -p device-results
printf 'sha=%s\nsuite=%s\n' "$GITHUB_SHA" "$CLEANUP_SUITE" > device-results/versions.txt
adb shell getprop ro.build.fingerprint >> device-results/versions.txt
sha256sum device-apks/*.apk > device-results/apks.txt
adb install --no-streaming -t device-apks/app-debug.apk
adb install --no-streaming -t device-apks/app-debug-androidTest.apk
if [[ "$CLEANUP_SUITE" != shortcut ]]; then
    adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
fi

collect() {
    adb exec-out screencap -p > device-results/last.png || true
    adb pull "/sdcard/Android/data/$app/files/cloud-ui-failures" device-results/ || true
    adb logcat -b crash -d > device-results/crash.txt || true
    adb logcat -b events -d -v time -s wm_create_activity wm_new_intent wm_resume_activity wm_pause_activity wm_destroy_activity > device-results/navigation.txt || true
    adb logcat -d -v raw -s StagedRows:I | grep '^{' > device-results/rows.jsonl || true
}
trap collect EXIT

run_class() {
    local name=$1 count=$2
    local file="device-results/$name.txt"
    timeout 600s adb shell am instrument -w -r -e allowSyntheticMediaProbe true \
        -e class "com.tabula.v3.$name" "$app.test/androidx.test.runner.AndroidJUnitRunner" \
        | tr -d '\r' | tee "$file"
    test "$(grep -c '^INSTRUMENTATION_STATUS_CODE: 0$' "$file")" -eq "$count"
    grep -Eq "^OK \\($count tests?\\)$" "$file"
}
case "$CLEANUP_SUITE" in
    rows) run_class StagedCleanupRowsDeviceTest 3 ;;
    cards) run_class CleanupCardsDeviceTest 3 ;;
    shortcut) run_class CleanupShortcutGateDeviceTest 1 ;;
    continuity)
        run_class CleanupContinuityDeviceTest 1
        run_class CleanupManagementDeviceTest 2
        ;;
    *) echo "Unexpected suite: $CLEANUP_SUITE" >&2; exit 2 ;;
esac
