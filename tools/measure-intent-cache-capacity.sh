#!/usr/bin/env bash
set -euo pipefail

results=${1:?usage: measure-intent-cache-capacity.sh RESULTS_DIR}
mkdir -p "$results"
exec 3>"$results/device-samples.tsv"
printf 'sample\tcapacity\tphase\tpid\tbytes\tduration_ns\tapply_return_ns\n' >&3

target=com.tabula.v3.recyclebin.test
runner=$target.test/androidx.test.runner.AndroidJUnitRunner
test_class=com.tabula.v3.data.intent.IntentVerdictCacheDeviceCapacityTest
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?set ANDROID_HOME or ANDROID_SDK_ROOT}}"
export PATH="$sdk/platform-tools:$PATH"
"$sdk/emulator/emulator" -version > "$results/emulator-version.txt" 2>&1
adb devices -l > "$results/adb-devices.txt"
adb shell getprop ro.build.fingerprint > "$results/device-fingerprint.txt"
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

measure() {
    local phase=$1 method=$2
    local log="$results/$sample-$capacity-$phase.txt"
    # Separate invocations and force-stops prevent in-process SharedPreferences reuse.
    adb shell am force-stop "$target"
    if ! timeout 90s adb shell am instrument -w -r -e class "$test_class#$method" \
        -e capacity "$capacity" -e sample "$sample" "$runner" > "$log" 2>&1; then
        cat "$log" >&2
        return 1
    fi
    tr -d '\r' < "$log" | grep -Fx 'OK (1 test)' >&2 || { cat "$log" >&2; return 1; }
    python3 - "$log" "$sample" "$capacity" "$phase" <<'PY'
import re
import sys
from pathlib import Path

path, sample, capacity, phase = sys.argv[1:]
pattern = (
    rf"TABULA_CACHE_SAMPLE phase={phase} capacity={capacity} sample={sample} "
    r"pid=(\d+) bytes=(\d+) duration_ns=(\d+) retained=(\d+)(?: apply_return_ns=(\d+))?"
)
matches = re.findall(pattern, Path(path).read_text(encoding="utf-8"))
assert len(matches) == 1, (path, matches)
pid, size, duration, retained, apply = matches[0]
assert int(pid) > 0 and int(size) > 0 and int(duration) > 0 and capacity == retained, (path, matches)
if phase == "write":
    assert 0 < int(apply) <= int(duration), (path, matches)
else:
    assert not apply, (path, matches)
print(pid, size, duration, apply or "-", sep="\t")
PY
}

# Rotate the capacity order to spread runner and emulator warm-up across the three sizes.
orders=("400 800 1200" "800 1200 400" "1200 400 800")
for sample in {1..5}; do
    read -r -a capacities <<< "${orders[$(((sample - 1) % 3))]}"
    for capacity in "${capacities[@]}"; do
        write=$(measure write seedAndMeasureWrite)
        printf '%s\t%s\twrite\t%s\n' "$sample" "$capacity" "$write" >&3
        read_result=$(measure read measureColdRead)
        printf '%s\t%s\tread\t%s\n' "$sample" "$capacity" "$read_result" >&3
        IFS=$'\t' read -r write_pid write_bytes _ <<< "$write"
        IFS=$'\t' read -r read_pid read_bytes _ <<< "$read_result"
        [[ $write_pid != "$read_pid" && $write_bytes == "$read_bytes" ]]
    done
done
cat "$results/device-samples.tsv"
