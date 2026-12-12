#!/usr/bin/env bash
# Optional prefetch. Never select Robolectric's offline resolver with missing or corrupt SDKs.
# --suite publishes a flat directory for Gradle. With no switch, populate the Maven cache
# for Android 14 and any extra versions passed on the command line.
set -uo pipefail

pins="$(dirname "$0")/robolectric-android-all.sha256"
flat="$HOME/robolectric-android-all"
suite=false
if [[ ${1:-} == --suite ]]; then
  suite=true
  versions=(14-robolectric-10818077-i6 9-robolectric-4913185-2-i6 4.4_r1-robolectric-r2-i6)
else
  versions=(14-robolectric-10818077-i6 "$@")
fi

valid() {
  local path="$1" expected="$2"
  [[ -s "$path" ]] || return 1
  if [[ -n "$expected" ]]; then
    printf '%s  %s\n' "$expected" "$path" | sha256sum --check --status
  else
    # Only additional, caller-supplied JARs may be unpinned.
    unzip -tqq "$path" >/dev/null 2>&1
  fi
}

prefetch() {
  local version="$1" jar="android-all-instrumented-$1.jar"
  local group_path="org/robolectric/android-all-instrumented/$1"
  local dir="$HOME/.m2/repository/$group_path" base tmp expected target
  [[ "$version" =~ ^[A-Za-z0-9._-]+$ && "$version" != .. ]] || return 1
  expected=$(awk -v name="$jar" '$2 == name {print $1}' "$pins") || return 1
  if $suite; then
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || return 1
    dir="$flat"
  fi
  target="$dir/$jar"
  if valid "$target" "$expected"; then
    echo "android-all cache hit: $jar"
    return 0
  fi
  mkdir -p "$dir" || return 1
  for base in \
    https://maven.aliyun.com/repository/central \
    https://repo.maven.apache.org/maven2 \
    https://repo1.maven.org/maven2; do
    tmp="$(mktemp "$dir/.$jar.XXXXXX")" || return 1
    if curl -fsSL --retry 2 --retry-delay 3 --max-time 60 -o "$tmp" "$base/$group_path/$jar" &&
       valid "$tmp" "$expected" && mv -f "$tmp" "$target"; then
      echo "android-all fetched from $base ($version, $(wc -c <"$target") bytes)"
      return 0
    fi
    echo "miss $base for $version"
    rm -f "$tmp"
  done
  return 1
}

complete=true
for version in "${versions[@]}"; do
  if ! prefetch "$version"; then
    echo "::warning::Robolectric android-all prefetch exhausted for $version (network or checksum). Gradle will retry at test time; this step does not fail the build."
    complete=false
  fi
done

if $suite && $complete; then
  echo "All three Robolectric runtime JARs passed SHA-256 checks in $flat"
  if [[ -n ${GITHUB_ENV:-} ]]; then
    echo "ROBO_ANDROID_ALL_DIR=$flat" >> "$GITHUB_ENV" || echo "::warning::Could not enable Robolectric offline mode"
  fi
fi
exit 0
