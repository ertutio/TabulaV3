#!/usr/bin/env bash
# This probe is intentionally restricted to disposable Android emulators.
set -euo pipefail
mkdir -p device-results
app=com.tabula.v3.recyclebin.test
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
adb shell getprop ro.build.fingerprint > device-results/image.txt
for attempt in {1..40}; do
  if adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'; then break; fi
  sleep 2
done
adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'
sha256sum -c artifacts/SHA256SUMS
if adb shell pm path "$app" | grep -q '^package:'; then
  echo "Expected a fresh AVD" >&2
  exit 1
fi
install_pair() {
  local side="$1" apk
  for apk in device-apks/"$side"/*.apk; do
    timeout 120s adb install --no-streaming -r -t "$apk" | tee -a device-results/install.txt
  done
}
probe() {
  local stage="$1" out="device-results/$1.txt"
  timeout 180s adb shell am instrument -w -r -e cleanupOverlay true \
    -e class "com.tabula.v3.CleanupOverlayUpgradeTest#$stage" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out"
  grep -Fx 'INSTRUMENTATION_STATUS_CODE: 0' "$out"
  grep -Fx 'OK (1 test)' "$out"
  grep -F "INSTRUMENTATION_STATUS: test=$stage" "$out"
  adb shell am force-stop "$app"
}
install_pair old
adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
probe seed
install_pair old
probe control
install_pair new
probe resume
