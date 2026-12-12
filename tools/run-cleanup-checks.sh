#!/usr/bin/env bash
# Only run against an isolated CI emulator. Keep the UI evidence even on failure.
set -euo pipefail
app=com.tabula.v3.recyclebin.test
run_adb() {
    local limit=$1
    shift
    timeout -k 5s "$limit" adb "$@"
}

test "$(run_adb 10s shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(run_adb 10s shell getprop ro.build.version.sdk | tr -d '\r')" = 36
existing=$(run_adb 15s shell pm list packages "$app" | tr -d '\r')
test -z "$existing"
mkdir -p device-results
printf 'sha=%s\nsuite=%s\n' "$GITHUB_SHA" "$CLEANUP_SUITE" > device-results/versions.txt
run_adb 10s shell getprop ro.build.fingerprint >> device-results/versions.txt
sha256sum device-apks/*.apk > device-results/apks.txt

# A disconnected AVD can leave adb waiting forever, even during failure collection.
collect() {
    printf 'exit=%s\n' "$1" > device-results/status.txt
    if [[ -n "${log_pid:-}" ]]; then
        kill "$log_pid" 2>/dev/null || true
    fi
    run_adb 5s devices -l >> device-results/status.txt 2>&1 || true
    ps -eo pid,stat,rss,comm | awk 'NR == 1 || $4 ~ /adb|qemu|emulator/' >> device-results/status.txt || true
    if [[ "$(run_adb 5s get-state 2>/dev/null || true)" != device ]]; then return 0; fi
    run_adb 10s exec-out screencap -p > device-results/last.png || true
    run_adb 25s pull "/sdcard/Android/data/$app/files/cloud-ui-failures" device-results/ || true
    run_adb 10s logcat -b crash -d > device-results/crash.txt || true
    run_adb 10s logcat -b events -d -v time -s wm_create_activity wm_new_intent wm_resume_activity wm_pause_activity wm_destroy_activity > device-results/navigation.txt || true
    run_adb 10s logcat -d -v raw -s StagedRows:I | grep '^{' > device-results/rows.jsonl || true
}
trap 'collect "$?"' EXIT

run_adb 120s install --no-streaming -t device-apks/app-debug.apk
run_adb 120s install --no-streaming -t device-apks/app-debug-androidTest.apk
if [[ "$CLEANUP_SUITE" != shortcut ]]; then
    run_adb 15s shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
fi
if [[ "$CLEANUP_SUITE" == cards ]]; then
    adb logcat -v threadtime -s TestRunner:I AndroidRuntime:E > device-results/card-runner.txt 2>&1 &
    log_pid=$!
fi

run_class() {
    local name=$1 count=$2
    local file="device-results/$name.txt"
    run_adb 600s shell am instrument -w -r -e allowSyntheticMediaProbe true \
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
