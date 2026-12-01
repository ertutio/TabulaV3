#!/usr/bin/env bash
set -euo pipefail

results=viewer-hd-results
mkdir -p "$results"
app=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
runner=com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner
git rev-parse HEAD > "$results/git-revision.txt"
sha256sum "$app" "$test_apk" > "$results/apk-sha256.txt"
adb devices -l > "$results/adb-devices.txt"
adb shell getprop > "$results/device-properties.txt"
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == 36 ]]
adb shell wm size > "$results/display.txt"
adb shell wm density >> "$results/display.txt"
adb install -r "$app" > "$results/install.txt"
adb install -r "$test_apk" >> "$results/install.txt"
adb shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_IMAGES >> "$results/install.txt" 2>&1
adb shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$results/install.txt" 2>&1
adb shell setprop log.tag.ViewerHdMeasure DEBUG

for mode in pilot full; do
  adb logcat -c
  status=0
  timeout -k 10s 420s adb shell am instrument -w -r -e class com.tabula.v3.ViewerHdMeasureDeviceTest \
    -e viewerMeasure "$mode" "$runner" > "$results/$mode-instrumentation.txt" 2>&1 || status=$?
  printf '%s\n' "$status" > "$results/$mode-exit.txt"
  adb logcat -d -v monotonic -s ViewerHdMeasure:I AndroidRuntime:E > "$results/$mode-logcat.txt"
  cat "$results/$mode-instrumentation.txt" "$results/$mode-logcat.txt"
  [[ "$status" == 0 ]]
  grep -Eq '^OK \(1 test\)[[:space:]]*$' "$results/$mode-instrumentation.txt"
  for event in compose request_start request_size request_success decode_complete draw; do
    grep -q "ViewerHdMeasure: $event " "$results/$mode-logcat.txt"
  done
done
