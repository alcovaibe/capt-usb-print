#!/usr/bin/env bash
# Synthetic CI emulator only. Never skip UpdateSmoke or recover a CAPT app ANR.
set -euo pipefail
package=com.cryonum.captusbprint.debug
mkdir -p update-ui-evidence
run_probe() {
  timeout 90 adb shell am instrument -w "$package/com.cryonum.captusbprint.UpdateSmoke" | tee /tmp/capt-update-smoke.txt
}
capture() {
  local target="$1"
  mkdir -p "$target"
  timeout 15 adb pull "/sdcard/Android/data/$package/files/updates-main.png" "$target/" >/dev/null 2>&1 || true
  timeout 15 adb pull "/sdcard/Android/data/$package/files/updates-result.png" "$target/" >/dev/null 2>&1 || true
  cp /tmp/capt-update-smoke.txt "$target/instrumentation.txt"
}
run_probe
capture update-ui-evidence/attempt-1
if ! grep -F 'CAPT_UPDATE_UI_SMOKE_PASSED' /tmp/capt-update-smoke.txt; then
  # Recover only a verified OS-owned ANR obscuring the CAPT window. Never
  # dismiss an application ANR or pass a failed assertion by itself.
  timeout 20 adb shell uiautomator dump /sdcard/capt-ci-launcher-window.xml
  timeout 15 adb exec-out cat /sdcard/capt-ci-launcher-window.xml > update-ui-evidence/launcher-window.xml
  recovery="$(python3 - <<'PY'
import re
from xml.etree import ElementTree as ET
root=ET.parse('update-ui-evidence/launcher-window.xml').getroot()
nodes=list(root.iter('node'))
titles={n.get('text') for n in nodes if n.get('package')=='android'}
if titles & {"Quickstep isn't responding", "Quickstep isn’t responding"}:
    print('launcher')
elif titles & {"System UI isn't responding", "System UI isn’t responding"}:
    # CI evidence 15534031699: Android owns the exact title and Wait button.
    # Do not terminate SystemUI; allow it to recover and retry the real test.
    buttons=[n for n in nodes if n.get('package')=='android'
             and n.get('resource-id')=='android:id/aerr_wait'
             and n.get('enabled')=='true' and n.get('clickable')=='true']
    assert len(buttons)==1, 'No unique enabled system ANR Wait control'
    bounds=re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]',buttons[0].get('bounds',''))
    assert bounds, 'Invalid system ANR button bounds'
    x1,y1,x2,y2=map(int,bounds.groups())
    assert x2>x1 and y2>y1, 'Empty system ANR button bounds'
    print(f'wait {(x1+x2)//2} {(y1+y2)//2}')
else:
    raise AssertionError('No verified system/Quickstep ANR; preserve real test failure')
PY
)"
  if [[ "$recovery" == launcher ]]; then
    home="$(timeout 15 adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tr -d '\r' | tail -n 1)"
    [[ "$home" == com.android.launcher3/* ]]
    timeout 15 adb shell am force-stop com.android.launcher3
  elif [[ "$recovery" =~ ^wait\ ([0-9]+)\ ([0-9]+)$ ]]; then
    timeout 15 adb shell input tap "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}"
  else
    exit 1
  fi
  timeout 20 adb shell am start -W -n "$package/com.cryonum.captusbprint.MainActivity"
  run_probe
  capture update-ui-evidence/attempt-2
fi
# A recovery never counts as success. The original real UI/provider assertions must pass.
grep -F 'CAPT_UPDATE_UI_SMOKE_PASSED' /tmp/capt-update-smoke.txt
capture update-ui-evidence
