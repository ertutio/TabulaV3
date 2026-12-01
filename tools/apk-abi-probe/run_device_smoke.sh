#!/usr/bin/env bash
# #121 ABI 试产：设备安装与启动冒烟，并记录宿主设备的实际 ABI。
#
# 只验"装得上、起得来"。OCR 不在这里做——跑 IntentSampleOcrDeviceTest 需要
# 额外构建并安装 test APK，留真机复验。
#
# 每次安装前都会卸载，所以本脚本不构成"保留数据的覆盖升级"验证。
#
# 用法：run_device_smoke.sh <apk> <label> <outdir>
#
# 注意：android-emulator-runner 的 script 由 /usr/bin/sh（dash）执行，
# 不认识 `set -o pipefail`，所以这里不设它。
set -eu

APK="${1:-}"
LABEL="${2:-unknown}"
OUTDIR="${3:-smoke-$LABEL}"

if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  echo "ERROR: APK not found for label=$LABEL (got: '${APK}')" >&2
  echo '--- incoming tree ---' >&2
  find incoming -maxdepth 4 -type f 2>/dev/null >&2 || true
  exit 1
fi

mkdir -p "$OUTDIR"

{
  echo "label=$LABEL"
  echo "apk=$APK"
  echo "sha256=$(sha256sum "$APK" | awk '{print $1}')"
  echo "bytes=$(stat -c%s "$APK")"
  echo "apk_abis=$(unzip -Z1 "$APK" | grep '^lib/' | cut -d/ -f2 | sort -u | tr '\n' ' ')"
} > "$OUTDIR/apk.txt"

# --- 设备 ABI：本步骤最关键的记录 ---
adb wait-for-device
{
  echo "device_serial=$(adb get-serialno | tr -d '\r')"
  echo "abi_list=$(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
  echo "abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  echo "abi64=$(adb shell getprop ro.product.cpu.abi64 | tr -d '\r')"
  echo "abi32=$(adb shell getprop ro.product.cpu.abi32 | tr -d '\r')"
  echo "sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "release=$(adb shell getprop ro.build.version.release | tr -d '\r')"
  echo "model=$(adb shell getprop ro.product.model | tr -d '\r')"
  echo "is_emulator=$(adb shell getprop ro.kernel.qemu | tr -d '\r')"
} > "$OUTDIR/device.txt"
cat "$OUTDIR/device.txt"

DEVICE_ABI_LIST="$(sed -n 's/^abi_list=//p' "$OUTDIR/device.txt")"
PKG_ABIS="$(sed -n 's/^apk_abis=//p' "$OUTDIR/apk.txt")"

# --- 该包是否带设备所需架构 ---
installable=no
for abi in $PKG_ABIS; do
  case ",$DEVICE_ABI_LIST," in
    *",$abi,"*) installable=yes ;;
  esac
done
echo "installable_on_this_device=$installable" >> "$OUTDIR/device.txt"

if [ "$installable" != yes ]; then
  echo "SKIP: $LABEL cannot run on this device (device supports: $DEVICE_ABI_LIST)"
  echo "status=skipped_abi_mismatch" >> "$OUTDIR/device.txt"
  echo "note=本机 abilist 为 $DEVICE_ABI_LIST，不含该包所需架构" >> "$OUTDIR/device.txt"
  exit 0
fi

# --- 安装：每次先卸载，保证不是覆盖升级 ---
adb uninstall com.tabula.v3 > "$OUTDIR/uninstall.txt" 2>&1 || true
adb install -r -t "$APK" > "$OUTDIR/install.txt" 2>&1 || true
cat "$OUTDIR/install.txt"
if ! grep -q '^Success' "$OUTDIR/install.txt"; then
  echo "status=install_failed" >> "$OUTDIR/device.txt"
  exit 1
fi

# --- 启动一次，确认进程起得来 ---
adb shell am start -W -n com.tabula.v3/.MainActivity > "$OUTDIR/launch.txt" 2>&1 || true
sleep 5
adb shell pidof com.tabula.v3 | tr -d '\r' > "$OUTDIR/pid.txt" || true
if [ ! -s "$OUTDIR/pid.txt" ]; then
  echo "status=launch_failed" >> "$OUTDIR/device.txt"
  cat "$OUTDIR/launch.txt"
  exit 1
fi

echo "status=install_and_launch_ok" >> "$OUTDIR/device.txt"
echo "pid=$(cat "$OUTDIR/pid.txt")" >> "$OUTDIR/device.txt"
echo "ocr_smoke=not_run_here" >> "$OUTDIR/device.txt"
echo "upgrade_over_data=not_tested (安装前已卸载)" >> "$OUTDIR/device.txt"
