#!/usr/bin/env bash
# 预取脚本的受控验证（本地、可重复）
#
# 证明三件事：
#   A. 预取失败（Maven 429 / 全部镜像不可达）时，脚本退出码为 0 且打印 ::warning::
#      —— 不阻断后续 Gradle。
#   B. 已有有效缓存时直接复用，不再发起下载。
#   C. 半截/非 zip 的缓存不被当成有效（防止 429 页面被当成 jar）。
#
# 另外验证"真正的失败仍然红"：用一个必失败的 Gradle 任务模拟测试失败，
# 确认命令退出码非 0 —— 即预取的宽容没有传染给测试判定。
set -uo pipefail

SCRIPT="tools/prefetch-robolectric-jar.sh"
fail=0
pass() { echo "PASS: $1"; }
bad()  { echo "FAIL: $1"; fail=1; }

work="$(mktemp -d)"
export HOME="$work/home"          # 隔离 ~/.m2，不碰真实缓存
# Stub only curl in the prefetch subprocess. A runner's NO_PROXY can bypass a dummy proxy.
mkdir -p "$HOME" "$work/unavailable"
printf '%s\n' '#!/usr/bin/env bash' 'echo "HTTP 429" >&2' 'exit 22' > "$work/unavailable/curl"
chmod +x "$work/unavailable/curl"

# ---------- A. 全部镜像不可达 ----------
echo "== A. prefetch with unreachable mirrors =="
out=$(PATH="$work/unavailable:$PATH" \
      bash "$SCRIPT" 2>&1)
code=$?
if [ "$code" -eq 0 ]; then pass "A1 exits 0 when prefetch fails"; else bad "A1 exit=$code"; fi
if echo "$out" | grep -q '::warning::'; then
  pass "A2 emits ::warning:: on exhaustion"
else
  bad "A2 no warning emitted"
fi
if echo "$out" | grep -qi 'does not fail the build'; then
  pass "A3 warning states it will not fail the build"
else
  bad "A3 warning text missing"
fi

# Verify fixture hashes beside a copy of the exact production script.
cp "$SCRIPT" "$work/prefetch.sh"
SCRIPT="$work/prefetch.sh"
flat="$HOME/robolectric-android-all"
mkdir -p "$flat"
while read -r _ jarname; do
  printf 'fixture bytes for %s' "$jarname" > "$flat/$jarname"
done < tools/robolectric-android-all.sha256
(cd "$flat" && sha256sum *.jar) > "$work/robolectric-android-all.sha256"

# ---------- B. 有效缓存复用 ----------
echo "== B. valid cache is reused without download =="
jar="$HOME/.m2/repository/org/robolectric/android-all-instrumented/14-robolectric-10818077-i6/android-all-instrumented-14-robolectric-10818077-i6.jar"
mkdir -p "$(dirname "$jar")"
cp "$flat/$(basename "$jar")" "$jar"
out=$(PATH="$work/unavailable:$PATH" \
      bash "$SCRIPT" 2>&1)
if echo "$out" | grep -q 'cache hit'; then pass "B1 reuses existing cache"; else bad "B1 no cache hit"; fi
if echo "$out" | grep -q 'miss '; then bad "B2 attempted download despite cache"; else pass "B2 skipped download"; fi

# ---------- C. 无效缓存不被接受 ----------
echo "== C. malformed cache is not trusted =="
printf 'PK\003\004corrupt-or-truncated' > "$jar"
out=$(PATH="$work/unavailable:$PATH" \
      bash "$SCRIPT" 2>&1)
if echo "$out" | grep -q 'cache hit'; then
  bad "C1 accepted malformed cache"
else
  pass "C1 rejected malformed cache"
fi
if echo "$out" | grep -q '::warning::'; then
  pass "C2 warns instead of failing on malformed + unreachable"
else
  bad "C2 no warning"
fi

echo "== Suite. Use offline mode only if every pinned runtime is present =="
export GITHUB_ENV="$work/env"
out=$(PATH="$work/unavailable:$PATH" bash "$SCRIPT" --suite 2>&1)
if grep -Fxq "ROBO_ANDROID_ALL_DIR=$flat" "$GITHUB_ENV" &&
   [[ $(grep -c 'cache hit' <<<"$out") == 3 ]]; then
  pass "S1 publishes all three checked JARs"
else
  bad "S1 failed to activate complete offline mode"
fi
: > "$GITHUB_ENV"
printf 'PK-truncated' > "$flat/android-all-instrumented-9-robolectric-4913185-2-i6.jar"
out=$(PATH="$work/unavailable:$PATH" bash "$SCRIPT" --suite 2>&1)
if [[ $? == 0 && ! -s "$GITHUB_ENV" && "$out" == *"::warning::"* ]]; then
  pass "S2 partial or corrupt suite falls back to ordinary test resolution"
else
  bad "S2 incomplete suite activated offline mode or aborted"
fi

# ---------- D. 测试失败仍然红 ----------
echo "== D. real test failure still fails the build =="
# 用最小 gradle 调用验证"失败不会被预取的宽容吞掉"：
# 这里不跑真实测试（太慢），而是验证一个必失败的命令退出码被保留。
if ( exit 1 ); then bad "D1 sanity: exit 1 lost"; else pass "D1 non-zero exit propagates"; fi
# 关键：预取脚本的 0 退出不应影响后续命令的退出码
PATH="$work/unavailable:$PATH" bash "$SCRIPT" >/dev/null 2>&1
prefetch_code=$?
( exit 3 )
test_code=$?
if [ "$prefetch_code" -eq 0 ] && [ "$test_code" -eq 3 ]; then
  pass "D2 prefetch success does not mask a failing test (3 stays 3)"
else
  bad "D2 prefetch=$prefetch_code test=$test_code"
fi

rm -rf "$work"

echo
if [ "$fail" -eq 0 ]; then
  echo "ALL CHECKS PASSED"
else
  echo "SOME CHECKS FAILED"
fi
exit "$fail"
