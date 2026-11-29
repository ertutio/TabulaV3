#!/usr/bin/env bash
set -euo pipefail

app=com.tabula.v3.recyclebin.test
runner=$app.test/androidx.test.runner.AndroidJUnitRunner
method=com.tabula.v3.IntentBatchPageFlowTest#snackbarUndoRestoresOnlyTheSelectedIntentPhoto
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell getprop ro.build.fingerprint > device-results/fingerprint.txt
adb shell wm size > device-results/display.txt
adb shell wm density >> device-results/display.txt
for round in 1 2 3; do
    case "$round" in
        1) sizes=(0 64 256) ;;
        2) sizes=(64 256 0) ;;
        3) sizes=(256 0 64) ;;
    esac
    for size in "${sizes[@]}"; do
        dest="device-results/round-$round-rows-$size"
        mkdir -p "$dest"
        adb shell pm clear "$app"
        adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
        adb logcat -c
        status=0
        timeout 240s adb shell am instrument -w -r -e class "$method" -e mediaBenchExtraRows "$size" "$runner" > "$dest/instrumentation.txt" 2>&1 || status=$?
        adb logcat -d -v brief -s TabulaMediaBench:I System.out:I > "$dest/logcat.txt"
        test "$status" -eq 0
        grep -Fx 'OK (1 test)' "$dest/instrumentation.txt"
        grep -F "[media-bench-fixtures] scope=separate_source requested=$size indexed=$size" "$dest/logcat.txt"
        test "$(grep -c 'TabulaMediaBench.*action=submit selected=1 queries=' "$dest/logcat.txt")" -eq 1
        test "$(grep -c 'TabulaMediaBench.*action=undo selected=1 queries=' "$dest/logcat.txt")" -eq 1
    done
done
