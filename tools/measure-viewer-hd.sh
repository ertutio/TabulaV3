#!/usr/bin/env bash
set -euo pipefail
PS4='+ viewer-hd:$LINENO: '
set -x

device() {
  timeout -k 5s 45s adb "$@"
}

results=viewer-hd-results
mkdir -p "$results"
mode=${1:-pilot}
case "$mode" in pilot|full) ;; *) exit 2 ;; esac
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
animation_scale=$(device shell settings get global animator_duration_scale | tr -d '\r')
printf 'animator_duration_scale=%s\n' "$animation_scale" >> "$results/display.txt"
# An unset Android setting uses 1x. Zero would skip the zoom animation under test.
[[ "$animation_scale" == null || "$animation_scale" =~ ^1(\.0+)?$ ]]
device install -r "$app" > "$results/install.txt"
device install -r "$test_apk" >> "$results/install.txt"
device shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_IMAGES >> "$results/install.txt" 2>&1
device shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$results/install.txt" 2>&1
package=com.tabula.v3.recyclebin.test
device shell dumpsys package "$package" > "$results/package-permissions.txt"
device shell setprop log.tag.ViewerHdMeasure DEBUG

host_snapshot() {
  date -u +'%FT%T.%3NZ'
  awk '/^(MemTotal|MemAvailable|SwapFree):/' /proc/meminfo
  timeout -k 1s 4s df -hP . "${ANDROID_AVD_HOME:-$HOME/.android/avd}" || true
  ps -eo pid,ppid,stat,rss,comm | awk 'NR == 1 || $5 ~ /^(qemu-system|emulator|adb)/'
  for file in /sys/fs/cgroup/memory.events /sys/fs/cgroup/memory.pressure; do
    if [[ -r "$file" ]]; then printf '%s\n' "$file"; cat "$file"; fi
  done
}

device_snapshot() {
  local name=$1
  shift
  timeout -k 2s 12s adb "$@" > "$results/$name" 2> "$results/$name.stderr" || true
}

log_file="$results/$mode-live-logcat.txt"
host_snapshot > "$results/host-samples.txt"
(
  for ((sample = 0; sample < 95; sample++)); do
    sleep 5
    host_snapshot
  done
) >> "$results/host-samples.txt" 2>&1 &
host_pid=$!
timeout -k 3s 480s adb logcat -b main -b system -b crash -b events -v threadtime \
  ViewerHdMeasure:I ViewerHdHost:I DeckScreen:V AndroidRuntime:V ActivityTaskManager:I \
  ActivityManager:I MediaProvider:I lmkd:I '*:S' > "$log_file" 2> "$results/$mode-live-logcat.stderr" &
log_pid=$!

finish() {
  local status=$?
  kill "$host_pid" "$log_pid" 2>/dev/null || true
  wait "$host_pid" "$log_pid" 2>/dev/null || true
  host_snapshot >> "$results/host-samples.txt"
  if ((status != 0)); then
    timeout -k 1s 6s adb devices -l > "$results/failure-adb-devices.txt" 2>&1 || true
    timeout -k 1s 6s sudo -n dmesg --level=err,warn > "$results/host-kernel.txt" 2>&1 || true
    timeout -k 1s 6s coredumpctl --no-pager list qemu-system-x86_64 > "$results/host-emulator-exit.txt" 2>&1 || true
    if [[ $(timeout -k 1s 5s adb get-state 2>/dev/null || true) == device ]]; then
      device_snapshot failure-activity.txt shell dumpsys activity activities
      device_snapshot failure-permissions.txt shell dumpsys package "$package"
      device_snapshot failure-screen.png exec-out screencap -p
    fi
  fi
  timeout -k 2s 25s adb pull "/sdcard/Android/data/$package/files/viewer-glass-evidence" \
    "$results/device-evidence" > "$results/device-evidence-pull.txt" 2>&1 || true
  awk '/ViewerHdMeasure[[:space:]]*:/ { print }' "$log_file" > "$results/$mode-logcat.txt"
  cat "$results/$mode-logcat.txt"
  return "$status"
}
trap finish EXIT

# Confirm the collector has written a fresh device line before starting the test.
marker="capture_started_${mode}_$(date +%s%N)"
device shell log -t ViewerHdHost "$marker"
for ((attempt = 0; attempt < 20; attempt++)); do
  grep -Fq "$marker" "$log_file" && break
  kill -0 "$log_pid"
  sleep 0.5
done
grep -Fq "$marker" "$log_file"

status=0
date -u +'%FT%T.%3NZ' > "$results/$mode-instrumentation-start.txt"
timeout -k 10s 420s adb shell am instrument -w -r -e class com.tabula.v3.ViewerHdMeasureDeviceTest \
  -e viewerMeasure "$mode" "$runner" 2>&1 | tee "$results/$mode-instrumentation.txt" || status=$?
printf '%s\n' "$status" > "$results/$mode-exit.txt"
[[ "$status" == 0 ]]
grep -Eq '^OK \(1 test\)[[:space:]]*$' "$results/$mode-instrumentation.txt"
for ((attempt = 0; attempt < 20; attempt++)); do
  grep -Fq "complete mode=$mode" "$log_file" && break
  kill -0 "$log_pid"
  sleep 0.5
done
for event in 'test .*complete mode=' compose request_start request_size request_success decode_complete draw; do
  grep -Eq "ViewerHdMeasure[[:space:]]*: $event" "$log_file"
done
