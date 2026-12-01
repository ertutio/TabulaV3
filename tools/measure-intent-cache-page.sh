#!/usr/bin/env bash
set -uo pipefail
results=page-results
mkdir -p "$results"
order=${INTENT_CAPACITY_ORDER:-}
count=${INTENT_CAPACITY_CANDIDATES:-}
if [[ ! "$order" =~ ^(AB|BA)$ || ! "$count" =~ ^(96|410|1000)$ ]]; then
  echo 'Invalid order or candidate count' | tee "$results/invalid-reason.txt"
  exit 1
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?set ANDROID_HOME or ANDROID_SDK_ROOT}}"
export PATH="$sdk/platform-tools:$PATH"
app_id=com.tabula.v3.recyclebin.test
test_package="$app_id.test"
runner="$test_package/androidx.test.runner.AndroidJUnitRunner"
app=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
printf 'order=%s\ncandidates=%s\n' "$order" "$count" > "$results/selection.txt"
git rev-parse HEAD > "$results/git-revision.txt"
sha256sum "$app" "$test_apk" > "$results/apk-sha256.txt"
timeout -k 5s 15s adb devices -l > "$results/adb-devices.txt" 2>&1 || true
timeout -k 5s 15s adb shell getprop > "$results/device-properties.txt" 2>&1 || true
timeout -k 5s 15s adb shell getprop ro.build.fingerprint > "$results/build-fingerprint.txt" 2> "$results/fingerprint-error.txt" || true
timeout -k 5s 15s adb logcat -G 16M > "$results/logcat-buffer.txt" 2>&1 || true
timeout -k 5s 15s adb logcat -c || true
status=1
if timeout -k 5s 180s adb install -r "$app" > "$results/install.txt" 2>&1 && timeout -k 5s 180s adb install -r "$test_apk" >> "$results/install.txt" 2>&1; then
  timeout -k 5s 15s adb shell pm grant "$app_id" android.permission.READ_MEDIA_IMAGES >> "$results/install.txt" 2>&1 || true
  timeout -k 5s 15s adb shell pm grant "$app_id" android.permission.READ_MEDIA_VISUAL_USER_SELECTED >> "$results/install.txt" 2>&1 || true
  status=0
  timeout -k 10s 4500s adb shell am instrument -w -r -e class 'com.tabula.v3.IntentCacheCapacityPageTest#measuresPairedCacheCapacities' \
    -e intentCapacityOrder "$order" -e intentCapacityCandidates "$count" "$runner" > "$results/instrumentation.txt" 2>&1 || status=$?
fi
printf '%s\n' "$status" > "$results/instrumentation-exit.txt"
timeout -k 5s 30s adb exec-out run-as "$app_id" cat files/intent-cache-page-rows.jsonl > "$results/rows.jsonl" 2> "$results/rows-error.txt" || true
timeout -k 5s 30s adb logcat -d > "$results/logcat.txt" 2>&1 || true
timeout -k 5s 15s adb devices -l > "$results/adb-devices-after.txt" 2>&1 || true
python3 - "$results" "$order" "$count" <<'PY'
import json
import re
from pathlib import Path
import sys

root, order, count = Path(sys.argv[1]), sys.argv[2], int(sys.argv[3])
rows = []
try:
    status = (root / 'instrumentation-exit.txt').read_text().strip()
    raw = (root / 'instrumentation.txt').read_text(errors='replace') if (root / 'instrumentation.txt').exists() else ''
    devices = (root / 'adb-devices-after.txt').read_text(errors='replace')
    fingerprint = (root / 'build-fingerprint.txt').read_text(errors='replace').strip()
    try:
        rows = [json.loads(line) for line in (root / 'rows.jsonl').read_text().splitlines() if line.strip()]
        (root / 'rows.json').write_text(json.dumps(rows, indent=2) + '\n')
    except (OSError, ValueError):
        if status == '0' and 'OK (1 test)' in raw.splitlines():
            raise
    if status != '0' or 'OK (1 test)' not in raw.splitlines():
        if status in ('124', '137'):
            reason = 'instrumentation timed out or was killed'
        elif 'offline' in devices.lower() or 'no devices' in raw.lower() or not any('\tdevice' in line for line in devices.splitlines()):
            reason = 'device unavailable or offline'
        elif 'AssertionError' in raw or 'FAILURES!!!' in raw:
            detail = next((r.get('reason') for r in reversed(rows) if r.get('phase') == 'invalid-entry'), None)
            reason = detail or 'instrumentation setup or assertion failed; inspect instrumentation.txt'
        else:
            reason = f'instrumentation or installation failed (exit {status}); inspect raw logs'
        raise ValueError(reason)
    if '/' not in fingerprint or ':' not in fingerprint or 'error:' in fingerprint.lower():
        raise ValueError('missing or invalid device build fingerprint; check ADB diagnostics')
    properties = (root / 'device-properties.txt').read_text(errors='replace').splitlines()
    if '[ro.build.version.sdk]: [36]' not in properties:
        raise ValueError('device did not report API 36')
    if len(rows) != 6:
        raise ValueError(f'expected six rows, got {len(rows)}')
    fixture_digests = {r['fixtureDigest'] for r in rows}
    if len(fixture_digests) != 1 or not re.fullmatch('[0-9a-f]{64}', next(iter(fixture_digests))):
        raise ValueError('missing or inconsistent ordered fixture digest')
    digests = []
    for i, letter in enumerate(order):
        group = rows[3*i:3*i+3]
        if [r['phase'] for r in group] != ['setup', 'measure', 'measure'] or [r['cacheState'] for r in group[1:]] != ['cold', 'warm']:
            raise ValueError(f'{letter}: incorrect phase order')
        for r in group:
            if r['sample'] != letter or r['cacheCapacity'] != {'A': 400, 'B': 1200}[letter] or r['candidateCount'] != count:
                raise ValueError(f'{letter}: incorrect identity or capacity')
        for r in group[1:]:
            digest = r['candidateDigest']
            if not isinstance(digest, str) or not re.fullmatch('[0-9a-f]{64}', digest):
                raise ValueError('missing candidate digest')
            digests.append(digest)
            if r['mode'] != 'segmented' or r['textAssist'] is not False or r['checkedCount'] != count:
                raise ValueError(f'{letter}: incorrect scan configuration or checked count')
            if r['ocrAttempts'] < 0 or r['cacheHits'] < 0 or r['ocrAttempts'] + r['cacheHits'] != count:
                raise ValueError(f'{letter}: inconsistent OCR counts')
            if not (0 < r['pageElapsedMs'] <= r['fullScanMs']):
                raise ValueError(f'{letter}: inconsistent timing')
            if not isinstance(r['segments'], list) or not r['segments'] or not isinstance(r['continueClicks'], list) or len(r['segments']) != len(r['continueClicks']) + 1:
                raise ValueError(f'{letter}: inconsistent segments or continue clicks')
    if len(set(digests)) != 1:
        raise ValueError('candidate digests differ between measurements')
except (OSError, ValueError, KeyError, TypeError, json.JSONDecodeError) as failure:
    (root / 'invalid-reason.txt').write_text(str(failure) + '\n')
    print(f'Invalid measurement: {failure}')
    sys.exit(1)
print('Validated paired capacity page measurements')
PY
