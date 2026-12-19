#!/usr/bin/env bash
set -euo pipefail
expected=${1:?Expected SDK required}
case "$expected" in 36|37.2) ;; *) exit 2;; esac
report="release-output/upgrade-check-api-$expected.txt"
rm -f "$report" release-output/upgrade-check.txt
bash tools/check-emulator-sdk.sh "$expected" "release-output/emulator-sdk-$expected.txt"
apk="release-output/$(cat release-output/emulator-release-name.txt)"
test -s "$apk"
pkg="com.cryonum.captusbprint"
if test -s upgrade-input/previous.apk; then
  adb install upgrade-input/previous.apk
  adb shell am start -W -n "$pkg/.MainActivity"
  adb shell am force-stop "$pkg"
  adb install -r "$apk"
  mode='upgraded an installed signed release without uninstall'
else
  adb install "$apk"
  mode='installed the first signed APK'
fi
adb shell am start -W -n "$pkg/.MainActivity"
adb shell pm path "$pkg" | grep -F 'package:'
adb shell dumpsys package "$pkg" | grep -F 'versionCode=' | head -1

# A user can move from the compatibility APK to the small device APK, and back.
universal="release-output/$(cat release-output/release-name.txt)"
adb shell am force-stop "$pkg"
adb install -r "$universal"
adb install -r "$apk"
adb shell am start -W -n "$pkg/.MainActivity"
printf 'PASS: API %s %s; signed x86_64 and universal/device APK migration without uninstall.\n' "$expected" "$mode" > "$report"
