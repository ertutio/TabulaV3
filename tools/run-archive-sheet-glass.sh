#!/usr/bin/env bash
set -euo pipefail

mkdir -p evidence
runner_state() {
  { echo "$1"; grep -E 'MemAvailable|SwapFree' /proc/meminfo;
    cat /sys/fs/cgroup/memory.events 2>/dev/null || true;
    ps -eo pid,rss,comm | grep -E 'qemu|emulator' || true;
    ss -ltn '( sport = :5554 or sport = :5555 )' || true;
    adb devices -l || true; } >> evidence/runner-state.txt
}
runner_state before
trap 'runner_state after' EXIT
adb install -r apks/app-debug.apk
adb install -r apks/app-debug-androidTest.apk
adb shell getprop ro.build.fingerprint > evidence/environment.txt
adb shell wm size >> evidence/environment.txt
adb shell wm density >> evidence/environment.txt
sha256sum apks/*.apk >> evidence/environment.txt
adb logcat -v threadtime -b crash -b system -b main > evidence/live-logcat.txt 2>&1 &
logcat_pid=$!
trap 'kill "$logcat_pid" 2>/dev/null || true; runner_state after' EXIT
runner=com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner
set +e
timeout 600s adb shell am instrument -w -r -e archiveMode "$ARCHIVE_MODE" -e class com.tabula.v3.ArchiveSheetRealDeckDeviceTest "$runner" > evidence/instrumentation.txt 2>&1
instrument_status=$?
set -e
cat evidence/instrumentation.txt
adb shell dumpsys window windows > evidence/windows.txt
adb logcat -d -v threadtime > evidence/logcat.txt
adb pull /sdcard/Android/data/com.tabula.v3.recyclebin.test/files/archive-glass-evidence evidence/measurements || true
test "$instrument_status" -eq 0
grep -Fx 'OK (1 test)' evidence/instrumentation.txt
test -s evidence/measurements/off.png
if [ "$ARCHIVE_MODE" = paired ]; then
  test -s evidence/measurements/on.png
  test -s evidence/measurements/dark-off.png
  test -s evidence/measurements/dark-on.png
  test -s evidence/measurements/dark-after-switch.png
  test "$(grep -c "^off round=" evidence/measurements/scrolls.txt)" -eq 3
  test "$(grep -c "^on round=" evidence/measurements/scrolls.txt)" -eq 3
  timeout 360s adb shell am instrument -w -r -e class com.tabula.v3.ArchiveSheetGlassDeviceTest "$runner" > evidence/component-instrumentation.txt 2>&1
  grep -Fx 'OK (4 tests)' evidence/component-instrumentation.txt
else
  test "$(grep -c "^off round=" evidence/measurements/scrolls.txt)" -eq 1
fi
