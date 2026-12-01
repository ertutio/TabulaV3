#!/usr/bin/env bash
# Robolectric android-all 预取（尽力执行，永不让 CI 失败）
#
# 背景：五个工作流原来各自内联了一段预取，结尾用 `test -s` 硬断言。
# Maven Central 对 GitHub runner 会返回 429，于是预取失败 → 整步失败 →
# build 红，而真正要跑的 Gradle 测试根本没开始。这类红是基础设施噪声，
# 不是代码问题（本仓库已多次被它绊住：45766362618、45783005456 等）。
#
# 本脚本的契约：
#   1. **已有有效缓存就直接复用**，不重复下载；
#   2. 下载先写临时文件，校验通过后才移入缓存目录（不会留下半截文件）；
#   3. 任何失败都只打 ::warning:: 并以 0 退出，让后续 Gradle 正常跑；
#   4. 真正的失败判定留给 Gradle：依赖解析失败、测试失败、设备断言失败
#      仍然会让 CI 红——本脚本不吞这些。
# 用法：bash tools/prefetch-robolectric-jar.sh [version ...]
set -uo pipefail

prefetch() {
  local version="$1"
  local jar="android-all-instrumented-${version}.jar"
  local group_path="org/robolectric/android-all-instrumented/${version}"
  local dir="${HOME}/.m2/repository/${group_path}"
  local target="$dir/$jar"
  local base url tmp

  if [ -s "$target" ] && head -c 2 "$target" | grep -q 'PK'; then
    echo "android-all cache hit: $target ($(wc -c <"$target") bytes)"
    return 0
  fi
  if ! mkdir -p "$dir"; then
    echo "::warning::cannot create $dir; Robolectric will fetch at test time"
    return 0
  fi

  for base in \
    https://maven.aliyun.com/repository/central \
    https://repo.maven.apache.org/maven2 \
    https://repo1.maven.org/maven2; do
    url="$base/$group_path/$jar"
    tmp="$(mktemp "$dir/.$jar.XXXXXX")" || continue
    if curl -fsSL --retry 2 --retry-delay 3 --max-time 120 -o "$tmp" "$url"; then
      if [ -s "$tmp" ] && head -c 2 "$tmp" | grep -q 'PK' && mv -f "$tmp" "$target"; then
        echo "android-all fetched from $base ($version, $(wc -c <"$target") bytes)"
        return 0
      fi
      echo "could not cache $jar from $base"
    else
      echo "miss $base for $version"
    fi
    rm -f "$tmp"
  done
  echo "::warning::Robolectric android-all prefetch exhausted for $version (Maven 429/network). Gradle will retry at test time; this step does not fail the build."
}

for version in 14-robolectric-10818077-i6 "$@"; do
  prefetch "$version"
done
