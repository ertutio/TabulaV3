#!/usr/bin/env bash
# Compare the signed debug pairs without an uninstall or a data clear. This AVD is disposable.
set -euo pipefail
app=com.tabula.v3.recyclebin.test
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
if adb shell pm path "$app" | grep -q '^package:'; then exit 1; fi
sha256sum -c artifacts/SHA256SUMS
mkdir -p device-results
for attempt in {1..40}; do
  if adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'; then break; fi
  sleep 2
done
adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'

collect_failure() {
  adb logcat -d -t 500 > device-results/failure-log.txt || true
  adb shell run-as "$app" cat files/selection-writes > device-results/failure-metrics.txt || true
  adb pull "/sdcard/Android/data/$app/files/cloud-ui-failures" device-results/ || true
}
trap collect_failure ERR
probe() {
  local method="$1" log="device-results/$round-$side-$1.txt"
  timeout 600s adb shell am instrument -w -r -e selectionSide "$side" \
    -e class "com.tabula.v3.CleanupSelectionWritesDeviceTest#$method" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$log"
  grep -Fx 'OK (1 test)' "$log"
  grep -Fx 'INSTRUMENTATION_STATUS_CODE: 0' "$log"
}
set -E
round=0
for side in old new new old old new; do
  round=$((round + 1))
  for apk in device-apks/"$side"/*.apk; do
    timeout 120s adb install --no-streaming -r -t "$apk"
  done
  adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
  if (( round == 1 )); then probe createFixtures; fi
  probe measureTwelveSelections
  adb shell am force-stop "$app"
  probe inspectAfterForceStop
  file="device-results/$round-$side.txt"
  adb exec-out run-as "$app" cat files/selection-writes | tee "$file"
  grep -Fx 'reopened=1000 chosen=8 cursorMatched=true' "$file"
done
