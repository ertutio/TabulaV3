#!/usr/bin/env bash
# 模拟器取证：预览页探针 + 真实回收站查看器设备测试。
#
# ## 为什么是独立脚本文件，而不是直接写在 workflow 的 `script:` 里
#
# `reactivecircus/android-emulator-runner` 的 `script:` 不是"写一个文件然后
# 执行"——它把内容**逐行**用 `/usr/bin/sh -c` 跑（Ubuntu 上 sh 是 dash）。
# 这带来两个坑，两个都真实踩过：
#
#   1. `/usr/bin/sh: 1: set: Illegal option -o pipefail`
#      dash 不支持 pipefail，脚本第一行就退出 2，探针和设备测试一行都没跑，
#      job 红了但跟实现毫无关系（run 45368399281 的三个 API 全是这个）。
#   2. 跨行变量、跨行 `if` 都不可靠：每一行是独立进程，`PROBE=$?` 拿不到
#      上一行的退出码。
#
# 所以 workflow 里只留一行 `bash tools/run-emulator-evidence.sh`，逻辑全部
# 放进这个文件：bash 语义确定、可本地跑、可 review。
#
# ## 退出码契约（与 tools/summarize-glass-evidence.py 对齐）
#
#   0 = 探针与设备测试都通过
#   1 = 有断言失败（实现问题，必须修）
#   2 = 环境中断 / 证据缺失（**未完成，不是通过**）
#
# 断言失败优先于环境中断。
#
# ## 环境变量
#
#   API_LEVEL       目标 API（默认取 $API_LEVEL，缺省 33）
#   VIEWER_ATTEMPTS 设备测试在环境中断时的尝试次数（默认 2；断言失败不重试）
#   TIMEOUT_CMD     超时保护命令（默认 `timeout`；置空则不加超时，供本地单测）
#   DEVICE_WAIT_SECONDS 等设备就绪的秒数上限（默认 30；0 = 只检查一次）
#   MODE            跑哪一段：viewer / probe / all（默认 all）
#   INSTALL_ATTEMPTS 装 APK 的尝试次数（默认 3；单测置 1）
#   OUT_DIR     结果目录（默认 device-results）
#   APK_APP     应用 APK 路径
#   APK_TEST    androidTest APK 路径
#   PROBE_CMD   探针命令（默认 python tools/run-liquid-glass-preview-probe.py）
#   CAPTURE_HOST_KERNEL=1 在第一次断连时采集 Linux runner 内核日志
set +e

API_LEVEL="${API_LEVEL:-33}"
OUT_DIR="${OUT_DIR:-device-results}"
APK_APP="${APK_APP:-app/build/outputs/apk/debug/app-debug.apk}"
APK_TEST="${APK_TEST:-app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk}"
PROBE_CMD="${PROBE_CMD:-python tools/run-liquid-glass-preview-probe.py}"

TEST_PKG="com.tabula.v3.recyclebin.test"
RUNNER="$TEST_PKG.test/androidx.test.runner.AndroidJUnitRunner"
VIEWER_CLASS="com.tabula.v3.RecycleBinViewerBackdropDeviceTest"
# 超时保护用哪个命令。默认 `timeout`（CI 上就是 coreutils 的那个）；
# 本地单测置空即直接调用 adb——MSYS 的 timeout.exe 无法 exec shell 脚本。
TIMEOUT_CMD="${TIMEOUT_CMD-timeout}"
# 跑哪一段：viewer（真实查看器设备测试）/ probe（预览页探针）/ all（两段都跑）。
# 拆开是为了在 workflow 里各用一次 emulator-runner：长探针会话会先把模拟器
# 耗尽，排在后面的设备测试永远跑不到（见 API 35 的历史记录）。
MODE="${MODE:-all}"

mkdir -p "$OUT_DIR"

if [ "$MODE" != probe ]; then
  rm -f -- "$OUT_DIR/instrumentation-viewer.txt"
fi

# 兜底结论：先写"未完成"，后续任一分支成功再覆盖。
#
# 为什么：脚本可能在任何一步被打断（模拟器没起来、job 超时被 kill、
# runner 回收），此时若一行都不写，汇总脚本只能报 `viewer(not-run)`，
# 连"是设备测试失败还是根本没跑到"都分不清（run 45467668904 即此）。
# 先落一份 2（未完成），任何真实结论都会把它覆盖掉。
case "$MODE" in
  probe) echo "viewer exit=na  # MODE=probe，本 job 不跑设备测试" > "$OUT_DIR/viewer-exit.txt" ;;
  *)     echo "viewer exit=2 reason=evidence_incomplete" > "$OUT_DIR/viewer-exit.txt" ;;
esac

# 设备侧证据目录（测试自己写的失败现场）
DEVICE_EVIDENCE_DIR="/sdcard/Android/data/$TEST_PKG/files/liquid-glass-failures"

# 失败时把设备侧证据拉回来：截图 + 无障碍树 + 前台 Activity + 权限 + logcat。
# 拉不到不算失败（测试可能压根没跑到写证据那一步），但会明确标注。
diagnostic_adb() {
  if [ -n "$TIMEOUT_CMD" ]; then
    "$TIMEOUT_CMD" -k 5s 15s adb "$@"
  else
    adb "$@"
  fi
}

device_ready() {
  if [ -n "$TIMEOUT_CMD" ]; then
    "$TIMEOUT_CMD" -k 1s 2s adb get-state 2>/dev/null | grep -qx 'device'
  else
    adb get-state 2>/dev/null | grep -qx 'device'
  fi
}

transport_error() {
  grep -Eiq "device offline|device( '[^']+')? not found|no devices/emulators found|error: closed|protocol fault|connection reset" "$1"
}

record_transport_loss() {
  local command="$1"
  {
    printf '%s transport unavailable after %s\n' "$(date -u +%FT%TZ)" "$command"
    diagnostic_adb devices -l
    ps -eo pid,stat,etime,rss,comm | grep -E 'PID|qemu|emulator'
  } >> "$OUT_DIR/adb-transport.txt" 2>&1

  if [ "${CAPTURE_HOST_KERNEL:-0}" = 1 ] && [ "${kernel_evidence_collected:-}" != yes ]; then
    kernel_evidence_collected=yes
    local kernel_log
    {
      printf '%s host kernel evidence after %s\n' "$(date -u +%FT%TZ)" "$command"
      if kernel_log=$(timeout -k 1s 5s sudo -n journalctl -k --since '5 minutes ago' --no-pager 2>&1); then
        printf '%s\n' "$kernel_log" | grep -Ei 'qemu|emulator|out of memory|oom|segfault' \
          || echo "No matching kernel messages in the last 5 minutes."
      else
        printf 'Host kernel log unavailable: %s\n' "$kernel_log"
      fi
    } > "$OUT_DIR/host-kernel.txt"
  fi
}

pull_device_evidence() {
  REASON="$1"
  if ! device_ready; then
    record_transport_loss "$REASON"
    echo "::warning::设备未就绪，已保存主机侧 ADB 和模拟器进程状态"
    return
  fi
  mkdir -p "$OUT_DIR/device-evidence"
  echo "=== 拉取设备侧证据（$REASON）==="

  # 1. 测试自己写的失败现场
  if diagnostic_adb pull "$DEVICE_EVIDENCE_DIR" "$OUT_DIR/device-evidence/" 2>&1; then
    echo "device evidence pulled"
  else
    echo "::warning::设备侧证据目录拉取失败（测试可能没跑到写证据那一步）"
  fi

  # 2. 前台 Activity + 权限状态（与测试写的独立留一份，便于快速判读）
  diagnostic_adb shell "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'" \
    > "$OUT_DIR/device-evidence/window-focus.txt" 2>&1
  diagnostic_adb shell "dumpsys package $TEST_PKG | grep -E 'READ_MEDIA|READ_EXTERNAL'" \
    > "$OUT_DIR/device-evidence/grants.txt" 2>&1

  # 3. logcat（主缓冲 + crash 缓冲）
  diagnostic_adb logcat -d -v threadtime > "$OUT_DIR/device-evidence/logcat.txt" 2>&1
  diagnostic_adb logcat -d -b crash -v threadtime > "$OUT_DIR/device-evidence/logcat-crash.txt" 2>&1

  ls -la "$OUT_DIR/device-evidence/" 2>/dev/null || true
}

echo "=== API $API_LEVEL: 真实查看器设备测试（先跑：会话越短越不容易掉线）==="
VIEWER=0
if [ "$MODE" = "probe" ]; then
  # 本 job 只跑预览探针：设备测试按设计不跑，写 na（不冒充通过，也不假装未完成）
  echo "viewer exit=na  # MODE=$MODE，本 job 不跑设备测试" | tee "$OUT_DIR/viewer-exit.txt"
  VIEWER=0
elif [ "$API_LEVEL" -ge 33 ]; then
  # 采样层要求 API 33+。低版本写 `na`：不算通过，也不把合法矩阵项判成未完成。
  VIEWER=2
  VIEWER_REASON=evidence_incomplete

  # `Boot completed` 打印之后 adb 还要一小会儿才认设备，此时 install 直接
  # 报 `device offline`（run 45400686137 的 API 35）。先等设备就绪，有上限。
  # 单测置 DEVICE_WAIT_SECONDS=0 时，只检查一次。
  wait_for_device() {
    local deadline=$((SECONDS + ${DEVICE_WAIT_SECONDS:-30}))
    until device_ready; do
      if [ "$SECONDS" -ge "$deadline" ]; then
        return 1
      fi
      sleep 2
    done
  }

  install_apks() {
    local install_attempt=1 install_log
    while [ "$install_attempt" -le "${INSTALL_ATTEMPTS:-3}" ]; do
      install_log="$OUT_DIR/install-attempt-$install_attempt.txt"
      if { adb install -r -t "$APK_APP" && adb install -r -t "$APK_TEST"; } > "$install_log" 2>&1; then
        cat "$install_log"
        return 0
      fi
      cat "$install_log"
      if ! transport_error "$install_log"; then
        return 1
      fi
      VIEWER_REASON=device_offline
      record_transport_loss "install attempt $install_attempt"
      if [ "$install_attempt" -ge "${INSTALL_ATTEMPTS:-3}" ] || ! wait_for_device; then
        return 1
      fi
      VIEWER_REASON=evidence_incomplete
      echo "::warning::安装 APK 失败（第 $install_attempt 次），等设备就绪后重试"
      install_attempt=$((install_attempt + 1))
    done
    return 1
  }

  if [ ! -f "$APK_TEST" ]; then
    VIEWER_REASON=missing_evidence
    echo "::error::缺少查看器测试 APK（$APK_TEST）"
  elif ! wait_for_device; then
    VIEWER_REASON=device_offline
    record_transport_loss "viewer startup"
    echo "::error::设备未就绪，查看器未执行"
  elif install_apks; then
    adb shell pm grant "$TEST_PKG" android.permission.READ_MEDIA_IMAGES 2>/dev/null
    adb shell pm grant "$TEST_PKG" android.permission.READ_MEDIA_VISUAL_USER_SELECTED 2>/dev/null

    ATTEMPT=1
    while [ "$ATTEMPT" -le "${VIEWER_ATTEMPTS:-2}" ]; do
      echo "--- viewer attempt $ATTEMPT ---"
      if [ -n "$TIMEOUT_CMD" ]; then
        $TIMEOUT_CMD 900s adb shell am instrument -w -r \
          -e allowSyntheticMediaProbe true \
          -e class "$VIEWER_CLASS" \
          "$RUNNER" > "$OUT_DIR/instrumentation-viewer.txt" 2>&1
      else
        adb shell am instrument -w -r \
          -e allowSyntheticMediaProbe true \
          -e class "$VIEWER_CLASS" \
          "$RUNNER" > "$OUT_DIR/instrumentation-viewer.txt" 2>&1
      fi
      AM=$?
      cp "$OUT_DIR/instrumentation-viewer.txt" "$OUT_DIR/instrumentation-viewer-attempt-$ATTEMPT.txt"
      cat "$OUT_DIR/instrumentation-viewer.txt"

      if grep -Eq '^(FAILURES!!!|INSTRUMENTATION_STATUS_CODE: -2)([[:space:]]|$)' \
          "$OUT_DIR/instrumentation-viewer.txt"; then
        # 断言失败必须失败：这是实现问题，重跑没有意义。
        # 但**必须**把现场拉回来，否则"为什么失败"只能靠猜。
        echo "::error::真实查看器设备测试断言失败（见 instrumentation-viewer.txt）"
        pull_device_evidence "viewer-assertion-failed"
        VIEWER=1
        break
      fi
      if [ "$AM" -eq 0 ] && grep -qE "^OK \(1 test\)[[:space:]]*$" "$OUT_DIR/instrumentation-viewer.txt"; then
        echo "viewer device test: OK"
        VIEWER=0
        break
      fi

      VIEWER_REASON=evidence_incomplete
      if transport_error "$OUT_DIR/instrumentation-viewer.txt" || ! device_ready; then
        VIEWER_REASON=device_offline
        record_transport_loss "viewer attempt $ATTEMPT (am exit=$AM)"
        if [ "$ATTEMPT" -lt "${VIEWER_ATTEMPTS:-2}" ] && wait_for_device; then
          echo "::warning::ADB 已恢复，重试设备测试（am exit=$AM）"
          ATTEMPT=$((ATTEMPT + 1))
          continue
        fi
      elif [ "$AM" -eq 124 ]; then
        pull_device_evidence "viewer-timeout"
      fi
      echo "::error::真实查看器设备测试未能执行完（am exit=$AM, reason=$VIEWER_REASON）"
      break
    done
  else
    echo "::error::安装 APK 失败，设备测试未执行（reason=$VIEWER_REASON）"
    VIEWER=2
  fi
  if [ "$VIEWER" -eq 2 ]; then
    echo "viewer exit=2 reason=$VIEWER_REASON" | tee "$OUT_DIR/viewer-exit.txt"
  else
    echo "viewer exit=$VIEWER" | tee "$OUT_DIR/viewer-exit.txt"
  fi
else
  echo "viewer exit=na  # API $API_LEVEL < 33，无采样层" | tee "$OUT_DIR/viewer-exit.txt"
  VIEWER=0
fi

PROBE=0
if [ "$MODE" = "viewer" ]; then
  # 本 job 只跑设备测试：探针按设计不跑。写一份"本 job 未执行"的 summary，
  # 汇总脚本据此判未完成——而不是把"没跑"当成通过。
  echo "probe exit=na  # MODE=$MODE，本 job 不跑预览探针"
  PROBE=0
else
  echo "=== API $API_LEVEL: 预览页探针 ==="
  # 用 `sh -c` 执行整串：PROBE_CMD 可能带参数或引号（测试里就传
  # `bash -c 'exit 1'`）。直接 `$PROBE_CMD` 会按空格拆开，引号被拆散。
  sh -c "$PROBE_CMD"
  PROBE=$?
  echo "probe exit=$PROBE"
  if [ "$PROBE" -ne 0 ]; then
    pull_device_evidence "probe-exit-$PROBE"
  fi
fi

echo "=== 合并结论 ==="
echo "probe=$PROBE viewer=$VIEWER"
if [ "$PROBE" -eq 1 ] || [ "$VIEWER" -eq 1 ]; then
  echo "result=assertion_failed"
  exit 1
fi
if [ "$PROBE" -ne 0 ] || [ "$VIEWER" -eq 2 ]; then
  if [ "${VIEWER_REASON:-}" = missing_evidence ]; then
    echo "result=missing_evidence"
  else
    echo "result=environment_interrupted"
  fi
  exit 2
fi
echo "result=pass"
exit 0
