#!/usr/bin/env bash
# Isolated AVD only. Retain the two screenshot sets even on an assertion failure.
set -euo pipefail
app=com.tabula.v3.recyclebin.test
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
if adb shell pm path "$app" | grep -q '^package:'; then exit 1; fi
sha256sum -c artifacts/SHA256SUMS
before_scale=$(adb shell settings get system font_scale | tr -d '\r')
restore_display() {
  adb shell wm size reset
  adb shell wm density reset
  if [[ $before_scale == null ]]; then
    adb shell settings delete system font_scale
  else
    adb shell settings put system font_scale "$before_scale"
  fi
}
trap restore_display EXIT
for attempt in {1..40}; do
  if adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'; then break; fi
  sleep 2
done
adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'
fail=0
for side in old new; do
  for apk in device-apks/"$side"/*.apk; do
    timeout 120s adb install --no-streaming -r -t "$apk"
  done
  adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
  for profile in light empty narrow; do
    dir=device-results/$side-$profile
    mkdir -p "$dir"
    adb shell am force-stop "$app"
    if [[ "$profile" == narrow ]]; then
      adb shell wm size 800x1600
      adb shell wm density 400
      adb shell settings put system font_scale 1.5
    else
      restore_display
      adb shell settings put system font_scale 1.0
    fi
    sleep 2
    adb shell wm size > "$dir/display.txt"
    adb shell wm density >> "$dir/display.txt"
    adb shell settings get system font_scale >> "$dir/display.txt"
    timeout 180s adb shell am instrument -w -r -e cleanupProfile "$profile" -e cleanupSide "$side" \
      -e class com.tabula.v3.CleanupExperienceDeviceTest \
      "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$dir/probe.txt" || fail=1
    if ! grep -Fx 'OK (1 test)' "$dir/probe.txt" || ! grep -Fx 'INSTRUMENTATION_STATUS_CODE: 0' "$dir/probe.txt"; then
      adb logcat -d -t 400 > "$dir/diagnostics.txt" || true
      adb pull "/sdcard/Android/data/$app/files/cloud-ui-failures" "$dir/" || true
      fail=1
    fi
    frames=(time card review)
    if [[ $profile == empty ]]; then
      frames=(empty)
    else
      adb exec-out run-as "$app" cat "files/cleanup-shots/$side-$profile.txt" > "$dir/entry.txt" || fail=1
      grep -Ex "side=$side profile=$profile firstActionableMs=[0-9]+ entryActions=1" "$dir/entry.txt" || fail=1
    fi
    for frame in "${frames[@]}"; do
      png="$profile-$frame.png"
      if adb shell run-as "$app" test -s "files/cleanup-shots/$side-$png"; then
        adb exec-out run-as "$app" cat "files/cleanup-shots/$side-$png" > "$dir/$png"
        file "$dir/$png" | grep -F 'PNG image data' || fail=1
      else
        fail=1
      fi
    done
    if adb shell run-as "$app" test -s "files/cleanup-shots/$side-$profile-failed.png"; then
      adb exec-out run-as "$app" cat "files/cleanup-shots/$side-$profile-failed.png" > "$dir/failed.png"
    fi
  done
done
exit "$fail"
