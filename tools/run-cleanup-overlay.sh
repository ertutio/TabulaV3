#!/usr/bin/env bash
# This probe is intentionally restricted to disposable Android emulators.
set -euo pipefail
mkdir -p device-results
app=com.tabula.v3.recyclebin.test
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 36
adb shell getprop ro.build.fingerprint > device-results/image.txt
for attempt in {1..40}; do
  if adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'; then break; fi
  sleep 2
done
adb shell sm list-volumes all | grep -Eq 'emulated;0[[:space:]]+mounted\b'
sha256sum -c artifacts/SHA256SUMS
if adb shell pm path "$app" | grep -q '^package:'; then
  echo "Expected a fresh AVD" >&2
  exit 1
fi
install_pair() {
  local side="$1" apk
  for apk in device-apks/"$side"/*.apk; do
    timeout 120s adb install --no-streaming -r -t "$apk" | tee -a device-results/install.txt
  done
}
probe() {
  local stage="$1" out="device-results/$1.txt"
  timeout 180s adb shell am instrument -w -r -e cleanupOverlay true -e from420 "${CLEANUP_FROM_420:-false}" -e from410 "${CLEANUP_FROM_410:-false}" \
    -e class "com.tabula.v3.CleanupOverlayUpgradeTest#$stage" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$out"
  grep -Fx 'INSTRUMENTATION_STATUS_CODE: 0' "$out"
  grep -Fx 'OK (1 test)' "$out"
  grep -F "INSTRUMENTATION_STATUS: test=$stage" "$out"
  adb shell am force-stop "$app"
  adb exec-out run-as "$app" cat "files/overlay-$stage.json" > "device-results/$stage.json"
  if [[ "$stage" == resume ]]; then
    adb exec-out run-as "$app" cat files/overlay-upgraded.json > device-results/upgraded.json
  fi
}
install_pair old
adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
probe seed
install_pair old
probe control
install_pair new
probe resume
python3 - <<'PY'
import json
import os
from pathlib import Path

def read(stage):
    row = json.loads(Path(f"device-results/{stage}.json").read_text())
    assert row.pop("stage") == stage
    return row

old, control, upgraded, final = map(read, ["seed", "control", "upgraded", "resume"])
assert old.pop("recognitions") == 48 and control.pop("recognitions") == 0
assert old == control
assert upgraded["recognitions"] == upgraded["requests"] == 0
assert old["reviews"] == upgraded["reviews"]
changes = [(a, b) for a, b in zip(old["checked"], upgraded["checked"]) if a != b]
assert len(old["checked"]) == len(upgraded["checked"]) == 48
if "true" in (os.environ.get("CLEANUP_FROM_410"), os.environ.get("CLEANUP_FROM_420")):
    assert not changes and old == {k: v for k, v in upgraded.items() if k != "recognitions"}
    assert len(old["selected"]) == 3 and old["selected"] == final["selected"]
else:
    assert len(changes) == 1
    before, after = changes[0]
    assert before["id"] == after["id"] and before["classification"] == "LOWER_PRIORITY" and after["classification"] == "KEEP"
    assert set(old["selected"]) - {before["id"]} == set(upgraded["selected"]) == set(final["selected"])
assert final["checked"][:48] == upgraded["checked"] and len(final["checked"]) == 50
for field in ("cursor", "retained", "recycled"):
    assert old[field] == upgraded[field] == final[field]
assert final["recognitions"] == 2 and final["requests"] == 1
PY

if [[ "${CLEANUP_FROM_420:-false}" == true ]]; then
  timeout 180s adb shell am instrument -w -r -e class com.tabula.v3.OrganizerUpgradeDeviceTest \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee device-results/undo.txt
  grep -Fx 'OK (1 test)' device-results/undo.txt
fi
