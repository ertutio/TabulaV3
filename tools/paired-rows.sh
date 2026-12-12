set -euo pipefail
pkg=com.tabula.v3.recyclebin.test
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
out=paired-rows
mkdir -p "$out"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
test -z "$(adb shell pm path "$pkg")"
test -z "$(adb shell pm path "$pkg.test")"
adb shell getprop ro.build.fingerprint | tee "$out/device.txt"
adb shell wm size >> "$out/device.txt"
adb shell wm density >> "$out/device.txt"
sha256sum before/*.apk after/*.apk | tee "$out/apks.txt"
# Same disposable AVD, eight clean installs. Balance app order and host drift.
order=(before after after before after before before after)
for n in "${!order[@]}"; do
    side=${order[$n]}
    key="$out/$n-$side"
    date -u >> "$out/timestamps.txt"
    echo "$key"
    adb install --no-streaming -t "$side/app-debug.apk"
    adb install --no-streaming -t "$side/app-debug-androidTest.apk"
    adb shell pm grant "$pkg" android.permission.READ_MEDIA_IMAGES
    adb shell pm path "$pkg" | grep -q '^package:'
    adb logcat -c
    status=0
    timeout 360s adb shell am instrument -w -r -e allowSyntheticMediaProbe true -e class com.tabula.v3.StagedCleanupRowsDeviceTest "$runner" | tr -d '\r' | tee "$key.txt" || status=$?
    adb logcat -d -v raw -s StagedRows:I | grep '^{' | tee "$key.jsonl" || true
    test "$status" -eq 0
    grep -Fxq 'OK (3 tests)' "$key.txt"
    test "$(grep -c '^INSTRUMENTATION_STATUS_CODE: 0$' "$key.txt")" = 3
    test "$(wc -l < "$key.jsonl")" -eq 3
    adb uninstall "$pkg.test"
    adb uninstall "$pkg"
done
python3 - <<'PY'
import pathlib, math, json, statistics
root=pathlib.Path('paired-rows')
allrows=[]
for f in sorted(root.glob('*.jsonl')):
    rows=[json.loads(line) for line in f.read_text().splitlines()]
    assert sorted(r['case'] for r in rows)==['many-days','same-day','unknown']
    for row in rows:
        n,side=f.stem.split('-')
        assert row['images']==300
        times=sorted(row['scrollTotalNs'])
        assert times and min(times)>0
        row.update(run=int(n),side=side,frameCount=len(times),medianMs=statistics.median(times)/1e6,p95Ms=times[math.ceil(.95*len(times))-1]/1e6)
        allrows.append(row)
assert len(allrows)==24
(root/'paired.json').write_text(json.dumps(allrows,indent=2))
for case in ['unknown','same-day','many-days']:
    for side in ['before','after']:
        values=[r for r in allrows if r['case']==case and r['side']==side]
        assert len(values)==4
        print(case,side,{k:round(statistics.median(r[k] for r in values),1) for k in ['initialComposed','firstLoadedObservedMs','frameCount','medianMs','p95Ms']})
PY
