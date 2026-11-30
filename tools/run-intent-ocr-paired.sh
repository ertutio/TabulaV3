#!/usr/bin/env bash
set -euo pipefail

app_id=com.tabula.v3.recyclebin.test
test_package="$app_id.test"
test_class=com.tabula.v3.IntentLargeBatchEntryUiTest
runner="$test_package/androidx.test.runner.AndroidJUnitRunner"
results=device-results/paired
mkdir -p "$results"
adb shell getprop ro.build.fingerprint > "$results/build-fingerprint.txt"
sha256sum device-apks/*.apk > "$results/apk-sha256.txt"
printf 'A (baseline)=%s\nB (candidate)=%s\n' "$INTENT_SCAN_BASELINE" "$GITHUB_SHA" > "$results/revisions.txt"

for sample in A1 B1 B2 A2; do
    case "$sample" in
        A*) revision=baseline; mode=legacy ;;
        B*) revision=debug; mode=segmented ;;
    esac
    sample_dir="$results/$sample"
    mkdir -p "$sample_dir"
    # Fresh app data and unique MediaStore sources isolate each sample.
    adb uninstall "$test_package" >> "$sample_dir/install.txt" 2>&1 || true
    adb uninstall "$app_id" >> "$sample_dir/install.txt" 2>&1 || true
    adb logcat -c
    if adb install "device-apks/app-$revision.apk" >> "$sample_dir/install.txt" 2>&1 &&
       adb install "device-apks/app-$revision-androidTest.apk" >> "$sample_dir/install.txt" 2>&1; then
        adb shell pm grant "$app_id" android.permission.READ_MEDIA_IMAGES >> "$sample_dir/install.txt" 2>&1 || true
        adb shell pm grant "$app_id" android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$sample_dir/install.txt" 2>&1 || true
        status=0
        timeout 600s adb shell am instrument -w -r -e class "$test_class" \
            -e intentScanMode "$mode" -e intentScanSample "$sample" "$runner" \
            > "$sample_dir/instrumentation.txt" 2>&1 || status=$?
        printf '%s\n' "$status" > "$sample_dir/instrumentation-exit.txt"
    fi
    adb logcat -d > "$sample_dir/logcat.txt" 2>&1 || true
    grep -F '[ocr-large-ui-benchmark] ' "$sample_dir/logcat.txt" > "$sample_dir/metrics.txt" || true
done

python3 - "$results" <<'PY'
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
prefix = "[ocr-large-ui-benchmark] "
summary = [
    "### Paired #112 OCR scan on the same API 36 emulator",
    "",
    "A → B then B → A. Each sample used a fresh install, a cold scan and a warm reopen.",
    "First result requires a visible, enabled fixture checkbox with OCR status. The harness clicked each new enabled Continue button once on detection (50 ms polling, no imposed wait). Full scan covers entry click to completion, including Continue clicks.",
    "Peak memory is process-lifetime VmHWM at completion, including setup and the preceding cold scan for warm rows. Raw metrics also record VmHWM before each click.",
    "",
    "| Sample | Cache | First result (ms) | Full scan (ms) | Decode (ms) | OCR (ms) | Decoded | OCR attempts | Hits | Peak RSS (KiB) | Continue clicks |",
    "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
]
invalid = []
for sample in ("A1", "B1", "B2", "A2"):
    folder = root / sample
    try:
        if (folder / "instrumentation-exit.txt").read_text().strip() != "0":
            raise ValueError("instrumentation command failed")
        if "OK (1 test)" not in (folder / "instrumentation.txt").read_text().splitlines():
            raise ValueError("instrumentation did not pass")
        rows = [json.loads(line.split(prefix, 1)[1])
                for line in (folder / "metrics.txt").read_text().splitlines()]
        if [row["phase"] for row in rows] != ["setup", "measure", "measure"]:
            raise ValueError(f"unexpected phases: {[row['phase'] for row in rows]}")
        if [row["cacheState"] for row in rows[1:]] != ["cold", "warm"]:
            raise ValueError("missing cold or warm measurement")
        sample_rows = []
        for row in rows[1:]:
            if row["mode"] != ("legacy" if sample.startswith("A") else "segmented"):
                raise ValueError("wrong scan mode")
            if not (row["candidateCount"] == row["ocrAttempts"] + row["cacheHits"] == 96
                    and 0 < row["pageElapsedMs"] <= row["fullScanMs"]
                    and row["analyzerMs"] >= 0
                    and row["processPeakAtCompletionKiB"] >= row["processPeakBeforeClickKiB"] > 0):
                raise ValueError(f"inconsistent metrics: {row}")
            sample_rows.append(
                f"| {sample} | {row['cacheState']} | {row['pageElapsedMs']} | {row['fullScanMs']} | "
                f"{row['decodeMs']:.1f} | {row['nativeRecognitionMs']:.1f} | "
                f"{row['decodedCount']} | {row['ocrAttempts']} | {row['cacheHits']} | "
                f"{row['processPeakAtCompletionKiB']} | {len(row['continueClicks'])} |"
            )
        summary.extend(sample_rows)
    except (OSError, ValueError, KeyError) as failure:
        invalid.append(f"{sample}: {failure}")
if invalid:
    summary.extend(["", "Invalid samples (see raw installer, instrumentation and logcat output):"])
    summary.extend(f"- {reason}" for reason in invalid)
(root / "summary.md").write_text("\n".join(summary) + "\n")
print("\n".join(summary))
sys.exit(bool(invalid))
PY
