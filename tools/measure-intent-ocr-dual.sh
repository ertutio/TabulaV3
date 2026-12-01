#!/usr/bin/env bash
set -euo pipefail

results=ocr-dual-results
app_id=com.tabula.v3.recyclebin.test
test_package="$app_id.test"
runner="$test_package/androidx.test.runner.AndroidJUnitRunner"
test_class='com.tabula.v3.IntentLargeBatchEntryUiTest#measureOcrExperimentOnDevice'
app_apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
mkdir -p "$results"
exec > >(tee "$results/measurement-log.txt") 2>&1

device_identity() {
    local dir=$1
    timeout 15s adb shell getprop ro.build.fingerprint > "$dir/build-fingerprint.txt" &&
    timeout 15s adb shell cat /proc/sys/kernel/random/boot_id > "$dir/boot-id.txt" &&
    timeout 15s adb shell getprop ro.build.version.sdk > "$dir/sdk.txt" &&
    timeout 15s adb shell getprop ro.product.cpu.abi > "$dir/abi.txt"
}

device_identity "$results"
timeout 15s adb devices -l > "$results/adb-devices.txt"
timeout 15s adb shell getprop > "$results/device-properties.txt"
timeout 15s adb shell cat /proc/cpuinfo /proc/meminfo > "$results/device-resources.txt"
timeout 120s adb install -r "$app_apk" | tee "$results/install.txt"
timeout 120s adb install -r "$test_apk" | tee -a "$results/install.txt"
timeout 15s adb logcat -G 16M || true

prepare_trial() {
    timeout 15s adb shell am force-stop "$app_id" &&
    timeout 30s adb shell pm clear "$app_id" | grep -Fx Success &&
    timeout 30s adb shell pm clear "$test_package" | grep -Fx Success &&
    timeout 15s adb shell pm grant "$app_id" android.permission.READ_MEDIA_IMAGES &&
    timeout 15s adb shell pm grant "$app_id" android.permission.READ_MEDIA_VISUAL_USER_SELECTED &&
    timeout 15s adb logcat -c
}

measure_trial() {
    local count=$1 label=$2 status=1
    local dir="$results/$count/$label"
    mkdir -p "$dir"
    echo "Measuring $count images $label"
    if device_identity "$dir" && prepare_trial > "$dir/setup.txt" 2>&1; then
        status=0
        timeout -k 10s 600s adb shell am instrument -w -r -e class "$test_class" \
            -e ocrExperimentMode "${label:0:1}" -e ocrExperimentCount "$count" "$runner" \
            > "$dir/instrumentation.txt" 2>&1 || status=$?
        timeout 30s adb exec-out run-as "$app_id" cat files/intent-ocr-dual-result.json \
            > "$dir/result.json" 2> "$dir/result-error.txt" || true
    fi
    printf '%s\n' "$status" > "$dir/instrumentation-exit.txt"
    timeout 15s adb shell cat /proc/sys/kernel/random/boot_id > "$dir/boot-id-after.txt" 2>&1 || true
    timeout 30s adb logcat -d > "$dir/logcat.txt" 2>&1 || true
}

measure_stage() {
    local count=$1
    local label
    for label in A1 B1 B2 A2; do
        measure_trial "$count" "$label"
    done
    python3 -B tools/gate-intent-ocr-dual.py "$results" "$count"
}

measure_stage 24
if [[ $(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["status"])' "$results/24/gate.json") == pass ]]; then
    measure_stage 96
fi
