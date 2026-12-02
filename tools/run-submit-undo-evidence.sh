#!/usr/bin/env bash
set -euo pipefail

results=device-results
mkdir -p "$results"
if [[ "$SUBMIT_UNDO_MODE" == viewport-1000-* ]]; then
    git rev-parse HEAD > "$results/head.txt"
    sha256sum device-apks/app-debug.apk device-apks/app-debug-androidTest.apk > "$results/apk-sha256.txt"
fi

capture() {
    adb logcat -d -v threadtime > "$results/logcat.txt" 2>&1 || true
    adb logcat -d -v threadtime -s SubmitUndoBenchmark > "$results/logcat-submit-undo.txt" 2>&1 || true
    adb logcat -d -v threadtime -s IntentBatchBenchmark > "$results/logcat-intent-batch.txt" 2>&1 || true
    capture_file submit-undo-failure.xml
    capture_file submit-undo-failure.png
    if [[ "$SUBMIT_UNDO_MODE" == viewport-* ]]; then
        capture_file submit-undo-test-events.jsonl
        for selected in 1 10; do
            for round in 1 2 3; do
                capture_file "submit-undo-viewport-${SUBMIT_UNDO_SIZE}-${selected}-${round}.png"
            done
        done
    fi
}

capture_file() {
    local file=$1 package
    for package in com.tabula.v3.recyclebin.test com.tabula.v3; do
        if adb shell -T run-as "$package" test -s "files/$file" 2>> "$results/diagnostics-capture.txt" &&
           adb exec-out run-as "$package" cat "files/$file" > "$results/$file.part" 2>> "$results/diagnostics-capture.txt" &&
           [[ -s "$results/$file.part" ]]; then
            mv "$results/$file.part" "$results/$file"
            return
        fi
    done
    rm -f "$results/$file.part"
}
trap capture EXIT

adb install -r device-apks/app-debug.apk
adb install -r device-apks/app-debug-androidTest.apk
adb shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_IMAGES || true
adb shell pm grant com.tabula.v3.recyclebin.test android.permission.READ_MEDIA_VISUAL_USER_SELECTED || true
adb shell wm size > "$results/display.txt"
adb shell wm density >> "$results/display.txt"
adb logcat -c

case "$SUBMIT_UNDO_SIZE" in
    100) duration=1800s ;;
    1000) duration=2400s ;;
    *) echo "Invalid library size: $SUBMIT_UNDO_SIZE" >&2; exit 1 ;;
esac
method="com.tabula.v3.IntentSubmitUndoBenchmarkTest#measuresSubmitAndUndoOn${SUBMIT_UNDO_SIZE}RowLibrary"
status=0
timeout -k 30s "$duration" adb shell am instrument -w -r \
    -e class "$method" -e submitUndoMode "$SUBMIT_UNDO_MODE" \
    com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner \
    > "$results/instrumentation.txt" 2>&1 || status=$?
printf '%s\n' "$status" > "$results/instrumentation-exit-code.txt"
cat "$results/instrumentation.txt"
if [[ "$status" == 0 && "${SUBMIT_UNDO_SCAN_EVIDENCE:-false}" == true && "$SUBMIT_UNDO_SIZE" == 100 ]]; then
    scan_status=0
    timeout -k 15s 300s adb shell am instrument -w -r \
        -e class 'com.tabula.v3.IntentBatchPageFlowTest#selectSubmitAndUndoWhileContinuedScanIsInFlight' \
        com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner \
        > "$results/instrumentation-inflight-scan.txt" 2>&1 || scan_status=$?
    printf '%s\n' "$scan_status" > "$results/instrumentation-inflight-scan-exit-code.txt"
    cat "$results/instrumentation-inflight-scan.txt"
    if [[ "$scan_status" != 0 ]]; then exit "$scan_status"; fi
    scan_log="$results/instrumentation-inflight-scan.txt"
    if ! grep -qx 'INSTRUMENTATION_CODE: -1' "$scan_log" ||
        ! grep -qx 'INSTRUMENTATION_STATUS_CODE: 0' "$scan_log" ||
        grep -Eq '^INSTRUMENTATION_STATUS_CODE: -|^INSTRUMENTATION_FAILED:' "$scan_log"; then
        echo "In-flight scan instrumentation did not pass" >&2
        exit 1
    fi
fi
exit "$status"
