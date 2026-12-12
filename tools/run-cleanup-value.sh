#!/usr/bin/env bash
# Run only on a new CI emulator, before seeding any other cleanup scenarios.
set -euo pipefail
app=com.tabula.v3.recyclebin.test
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
mkdir -p device-results
adb shell am force-stop "$app"
adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
status=0
timeout 2400s adb shell am instrument -w -r -e cleanupValue true \
  -e class com.tabula.v3.CleanupValueDeviceTest "$app.test/androidx.test.runner.AndroidJUnitRunner" \
  | tr -d '\r' | tee device-results/instrumentation-cleanup-value.txt || status=$?
adb exec-out run-as "$app" cat files/cleanup-value.jsonl > device-results/cleanup-value.jsonl || true
if [[ "$status" != 0 ]] || ! grep -Fxq 'OK (1 test)' device-results/instrumentation-cleanup-value.txt; then
  adb pull "/sdcard/Android/data/$app/files/cloud-ui-failures" device-results/ || true
  exit 1
fi
grep -Fxq 'INSTRUMENTATION_STATUS_CODE: 0' device-results/instrumentation-cleanup-value.txt
test "$(wc -l < device-results/cleanup-value.jsonl)" -eq 6
