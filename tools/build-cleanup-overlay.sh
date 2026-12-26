#!/usr/bin/env bash
# Build a test-only overlay control and candidate on the same runner / debug certificate.
set -euo pipefail
tag=V4.0.10
code=23
base=da2822cae666c52cc369645fba20307d472752df
if [[ "${CLEANUP_FROM_420:-false}" == true ]]; then
  [[ "${CLEANUP_FROM_410:-false}" == false && "${COMPARE_CLEANUP_UI:-false}" == false && "${MEASURE_SELECTION_WRITES:-false}" == false ]] || exit 2
  tag=V4.2.0
  code=25
  base=5c71dc2b0b8e0ca43b02cac3e3f33b444ede0cbd
elif [[ "${CLEANUP_FROM_410:-false}" == true ]]; then
  test "${MEASURE_SELECTION_WRITES:-false}" != true && test "${COMPARE_CLEANUP_UI:-false}" != true || {
    echo "Use the V4.1.0 flag only for the recovery probe" >&2
    exit 2
  }
  tag=V4.1.0
  code=24
  base=3f460ffe1936f667c4bb9c12349450f8a498d736
fi
old="$RUNNER_TEMP/cleanup-base"
probe=app/src/androidTest/java/com/tabula/v3/CleanupOverlayUpgradeTest.kt
if [[ "${MEASURE_SELECTION_WRITES:-false}" == true ]]; then
  probe=app/src/androidTest/java/com/tabula/v3/CleanupSelectionWritesDeviceTest.kt
elif [[ "${COMPARE_CLEANUP_UI:-false}" == true ]]; then
  probe=app/src/androidTest/java/com/tabula/v3/CleanupExperienceDeviceTest.kt
fi
test "$(git rev-parse "$tag^{commit}")" = "$base"
test -z "$(git status --porcelain)"
git worktree add --detach "$old" "$base"
cp "$probe" "$old/$probe"

mkdir -p device-apks/{old,new} artifacts
printf 'old=%s\nnew=%s\n' "$base" "$(git rev-parse HEAD)" | tee artifacts/commits.txt
sha256sum "$probe" | tee artifacts/probe.sha256
for side in old new; do
  work=$PWD
  if [[ "$side" == old ]]; then work="$old"; fi
  (
    cd "$work"
    bash tools/run-ci-gradle.sh --no-daemon --stacktrace :app:assembleDebug :app:assembleDebugAndroidTest
    # V4.1.0 already tracked the earlier version of the probe. Verify the copied
    # file too, and disallow any change outside this single androidTest path.
    git diff --exit-code HEAD -- . ":(exclude)$probe"
    test -z "$(git ls-files --others --exclude-standard -- app/src | grep -Fvx "$probe" || true)"
  )
  cmp "$probe" "$work/$probe"
  cp "$work/app/build/outputs/apk/debug/app-debug.apk" "device-apks/$side/"
  cp "$work/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" "device-apks/$side/"
done
sdk="$ANDROID_HOME/build-tools/35.0.0"
for side in old new; do
  for kind in app test; do
    package=com.tabula.v3.recyclebin.test
    apk=device-apks/$side/app-debug.apk
    if [[ "$kind" == test ]]; then
      package+=.test
      apk=device-apks/$side/app-debug-androidTest.apk
    fi
    "$sdk/aapt" dump badging "$apk" > "artifacts/$side-$kind.txt"
    grep -F "package: name='$package'" "artifacts/$side-$kind.txt"
    "$sdk/apksigner" verify --print-certs "$apk" | grep -F 'Signer #1 certificate SHA-256 digest:' > "artifacts/$side-$kind.cert"
    cmp artifacts/old-app.cert "artifacts/$side-$kind.cert"
  done
done
grep -F "versionCode='$code'" artifacts/old-app.txt
grep -F "versionCode='27'" artifacts/new-app.txt
sha256sum device-apks/*/*.apk | tee artifacts/SHA256SUMS
