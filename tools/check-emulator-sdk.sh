#!/usr/bin/env bash
# SDK_INT alone cannot distinguish Android 17.0, 17 QPR1 and 17 QPR2.
set -euo pipefail
expected=${1:?Expected SDK required}
report=${2:?SDK evidence path required}
case "$expected" in 29|36|37.2) ;; *) echo "Unexpected SDK: $expected" >&2; exit 2;; esac
rm -f -- "$report"
major=${expected%%.*}
actual=$(timeout 20 adb shell getprop ro.build.version.sdk | tr -d '\r')
[[ "$actual" == "$major" ]] || { echo "Expected API $major, got $actual" >&2; exit 2; }
if [[ "$expected" == *.* ]]; then
  full=$(timeout 20 adb shell getprop ro.build.version.sdk_full | tr -d '\r')
  [[ "$full" == "$expected" ]] || { echo "Expected SDK $expected, got $full" >&2; exit 2; }
fi
mkdir -p "$(dirname "$report")"
printf '%s\n' "$expected" > "$report"
echo "Verified emulator SDK $expected"
