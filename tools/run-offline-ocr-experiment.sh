#!/usr/bin/env bash
set -euo pipefail

phase=$1
app=com.tabula.v3.recyclebin.test
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
root=offline-ocr-results
page_class=com.tabula.v3.IntentLargeBatchEntryUiTest
quality_class=com.tabula.v3.IntentOfflineOcrQualityTest
flow_class=com.tabula.v3.IntentBatchPageFlowTest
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
    grep -E 'OfflineOcrSegment|[[]ocr-large-ui-benchmark[]]|IntentBatchBenchmark|PpOcrExperiment|[[]offline-ocr-quality[]]' \
        "$dest/logcat.txt" > "$dest/metrics.txt" || true
    if (( status != 0 )) || ! grep -Fxq "OK ($expected test$(if (( expected != 1 )); then printf s; fi))" \
        "$dest/instrumentation.txt"; then
        cat "$dest/instrumentation.txt"
        # Keep native runtime errors in the job log even if artifact download is delayed.
        grep -E 'OpenCVUtils.*Failed to initialize|PpOcrExperiment.*event=initialize|Caused by:.*(onnxruntime|opencv)' \
            "$dest/logcat.txt" | tail -25 || true
        return 1
    fi
}

measure() {
    local sample=$1 apk=$2 engine=$3
    fresh_install "$apk" "$root/$sample"
    instrument "$root/$sample" "$page_class" 1 -e intentScanSample "$sample" -e offlineOcrEngine "$engine"
    python3 tools/summarize-offline-ocr-page.py "$root/$sample" "$engine" | tee "$root/$sample/summary.json"
}

disable_network() {
    adb shell cmd connectivity airplane-mode enable
    adb shell svc wifi disable
    adb shell svc data disable
    for _ in $(seq 1 15); do
        adb shell dumpsys connectivity | tr -d '\r' > "$root/connectivity-offline.txt"
        if grep -Fq 'Active default network: none' "$root/connectivity-offline.txt"; then
            break
        fi
        sleep 1
    done
    grep -Fq 'Active default network: none' "$root/connectivity-offline.txt"
    test "$(adb shell settings get global airplane_mode_on | tr -d '\r')" = 1
}

quality_suite() {
    local method=$1 name=$2 expected=$3 dest="$root/$2"
    local status=0
    instrument "$dest" "$quality_class#$method" 1 -e offlineOcrQuality ppocr || status=$?
    adb pull "/sdcard/Android/data/$app/files/offline-ocr-quality/$name.jsonl" "$dest/$name.jsonl" || return 1
    python3 tools/report-offline-ocr-quality.py "$dest/$name.jsonl" "$expected" > "$dest/report.md" || return 1
    test "$status" = 0
}

lifecycle() {
    local method
    for method in progressStopAndLateRecognitionAreVisibleThroughRealEntry \
        changingSourceWhileRecognitionRunsRejectsLateOldResult \
        backgroundResumeDuringThirdSegmentPreservesPublishedResults; do
        fresh_install B "$root/$method"
        instrument "$root/$method" "$flow_class#$method" 1 -e offlineOcrLateReturn ppocr
        grep -Fq 'late native result returned: pp-ocrv5-' "$root/$method/metrics.txt"
    done
}

adb shell getprop ro.build.fingerprint > "$root/build-fingerprint.txt"
adb shell getprop ro.product.cpu.abilist > "$root/abi.txt"
adb shell cat /proc/sys/kernel/random/boot_id > "$root/boot-id.txt"
case "$phase" in
    baseline) measure A0 A tesseract ;;
    quality)
        disable_network
        fresh_install B "$root/smoke"
        instrument "$root/smoke" "$quality_class#offlineSmoke" 1 -e offlineOcrQuality ppocr
        grep -Fq 'cache isolation verified in both directions' "$root/smoke/metrics.txt"
        quality_status=0
        if quality_suite compareSevenGold seven 7; then
            quality_suite compareExpanded96 expanded96 96 || quality_status=$?
        else
            quality_status=1
        fi
        lifecycle
        exit "$quality_status"
        ;;
    paired)
        disable_network
        measure A1 A tesseract
        measure B1 B ppocr
        measure B2 B ppocr
        measure A2 A tesseract
        ;;
    *) exit 2 ;;
esac
