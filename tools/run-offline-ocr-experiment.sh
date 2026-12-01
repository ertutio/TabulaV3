#!/usr/bin/env bash
set -euo pipefail

phase=$1
app=com.tabula.v3.recyclebin.test
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
root=offline-ocr-results
page_class=com.tabula.v3.IntentLargeBatchEntryUiTest
fresh_install() {
    local apk=$1 dest=$2
    mkdir -p "$dest"
    adb uninstall "$app.test" >> "$dest/install.txt" 2>&1 || true
    adb uninstall "$app" >> "$dest/install.txt" 2>&1 || true
    adb install "$root/$apk.apk" >> "$dest/install.txt" 2>&1
    adb install "$root/test.apk" >> "$dest/install.txt" 2>&1
    adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES >> "$dest/install.txt" 2>&1
    adb shell pm grant "$app" android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$dest/install.txt" 2>&1
}

instrument() {
    local dest=$1 cases=$2 expected=$3
    shift 3
    mkdir -p "$dest"
    adb logcat -c
    local status=0
    timeout 12m adb shell am instrument -w -r -e class "$cases" "$@" "$runner" \
        > "$dest/instrumentation.txt" 2>&1 || status=$?
    printf '%s\n' "$status" > "$dest/instrumentation-exit.txt"
    adb logcat -d > "$dest/logcat.txt" 2>&1 || true
    grep -E 'OfflineOcrSegment|[[]ocr-large-ui-benchmark[]]|IntentBatchBenchmark|PpOcrExperiment' \
        "$dest/logcat.txt" > "$dest/metrics.txt" || true
    if (( status != 0 )) || ! grep -Fxq "OK ($expected test$(if (( expected != 1 )); then printf s; fi))" \
        "$dest/instrumentation.txt"; then
        cat "$dest/instrumentation.txt"
        return 1
    fi
}

measure() {
    local sample=$1 apk=$2 engine=$3
    fresh_install "$apk" "$root/$sample"
    instrument "$root/$sample" "$page_class" 1 -e intentScanSample "$sample" -e offlineOcrEngine "$engine"
    python3 tools/summarize-offline-ocr-page.py "$root/$sample" "$engine" | tee "$root/$sample/summary.json"
}

adb shell getprop ro.build.fingerprint > "$root/build-fingerprint.txt"
adb shell getprop ro.product.cpu.abilist > "$root/abi.txt"
adb shell cat /proc/sys/kernel/random/boot_id > "$root/boot-id.txt"
case "$phase" in
    baseline) measure A0 A tesseract ;;
    *) exit 2 ;;
esac
