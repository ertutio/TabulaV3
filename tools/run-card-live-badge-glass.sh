#!/usr/bin/env bash
set -euo pipefail

mkdir -p evidence
adb install -r apks/app-debug.apk
adb install -r apks/app-debug-androidTest.apk
adb shell getprop ro.build.fingerprint > evidence/environment.txt
adb shell wm size >> evidence/environment.txt
adb shell wm density >> evidence/environment.txt
sha256sum apks/*.apk >> evidence/environment.txt
runner=com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner
set +e
timeout 600s adb shell am instrument -w -r -e class com.tabula.v3.CardLiveBadgeRealDeckDeviceTest,com.tabula.v3.CardLiveBadgeMissingPhotoDeviceTest "$runner" > evidence/instrumentation.txt 2>&1
instrument_status=$?
set -e
cat evidence/instrumentation.txt
adb shell dumpsys window windows > evidence/windows.txt
adb logcat -d -v threadtime > evidence/logcat.txt
adb pull /sdcard/Android/data/com.tabula.v3.recyclebin.test/files/card-live-glass evidence/measurements || true
test "$instrument_status" -eq 0
grep -Fx 'OK (3 tests)' evidence/instrumentation.txt
for label in {shuffle,draw}-{light,dark}-{off,on}; do
  test -s "evidence/measurements/$label-framestats.txt"
  test "$(find evidence/measurements -name "$label-*-badge.png" -type f | wc -l)" -eq 2
  grep -E "^$label sdk=.*monotonicNs=.* rows=[1-9][0-9]* gestures=4$" evidence/measurements/diagnostics.txt
done
