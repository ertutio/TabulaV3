#!/usr/bin/env bash
set -euo pipefail
PS4='+ viewer-hd:$LINENO: '
set -x

device() {
  timeout -k 5s 45s adb "$@"
}

results=viewer-hd-results
mkdir -p "$results"
app=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
runner=com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner
git rev-parse HEAD > "$results/git-revision.txt"
sha256sum "$app" "$test_apk" > "$results/apk-sha256.txt"
device devices -l > "$results/adb-devices.txt"
device shell getprop > "$results/device-properties.txt"
[[ $(device shell getprop ro.build.version.sdk | tr -d '\r') == 36 ]]
device shell wm size > "$results/display.txt"
device shell wm density >> "$results/display.txt"
device install -r "$app" > "$results/install.txt"
device install -r "$test_apk" >> "$results/install.txt"
device shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_IMAGES >> "$results/install.txt" 2>&1
device shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$results/install.txt" 2>&1
device shell dumpsys package com.tabula.v3.recyclebin.test > "$results/package-permissions.txt"
trap '
  if [[ $? != 0 ]]; then
    timeout -k 3s 12s adb shell dumpsys window > "$results/failure-window.txt" || true
    timeout -k 3s 12s adb logcat -d -t 1000 > "$results/failure-logcat.txt" || true
  fi
' EXIT
device shell setprop log.tag.ViewerHdMeasure DEBUG

for mode in pilot full; do
  device logcat -c
  status=0
  timeout -k 10s 420s adb shell am instrument -w -r -e class com.tabula.v3.ViewerHdMeasureDeviceTest \
    -e viewerMeasure "$mode" "$runner" 2>&1 | tee "$results/$mode-instrumentation.txt" || status=$?
  printf '%s\n' "$status" > "$results/$mode-exit.txt"
  log_status=0
  device logcat -d -v monotonic -s ViewerHdMeasure:I AndroidRuntime:E > "$results/$mode-logcat.txt" || log_status=$?
  cat "$results/$mode-logcat.txt"
  [[ "$log_status" == 0 ]]
  [[ "$status" == 0 ]]
  grep -Eq '^OK \(1 test\)[[:space:]]*$' "$results/$mode-instrumentation.txt"
  for event in compose request_start request_size request_success decode_complete draw; do
    grep -q "ViewerHdMeasure: $event " "$results/$mode-logcat.txt"
  done
done
