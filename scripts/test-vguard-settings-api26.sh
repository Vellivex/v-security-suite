#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Run beside VGuardSettingsReturnTest on the disposable API 26 emulator only.
# The test launches the two real Settings activities. This observer never launches
# an activity, changes a setting, starts UiAutomation or records window content.
set -euo pipefail
adb=("${ANDROID_HOME:?}/platform-tools/adb" -s emulator-5554)
prop() { timeout 5 "${adb[@]}" shell getprop "$1" | tr -d '\r'; }
[[ "$(prop ro.build.version.sdk)" == 26 && "$(prop ro.hardware)" =~ ^(ranchu|goldfish)$ ]]
focused() {
  timeout 5 "${adb[@]}" shell dumpsys window windows | tr -d '\r' |
    awk -v full="$1" -v short="com.android.settings/.${1#com.android.settings/com.android.settings.}" '
      /mCurrentFocus=Window\{/ {
        if (index($0, " " full "}") || index($0, " " short "}")) seen=1
      } END {exit !seen}'
}
for page in AccessibilitySettingsActivity WifiSettingsActivity; do
  expected='com.android.settings/com.android.settings.Settings$'"$page"
  deadline=$((SECONDS + 55))
  seen=false
  while (( SECONDS < deadline )); do
    if focused "$expected"; then
      sleep 0.6
      if focused "$expected"; then
        timeout 5 "${adb[@]}" shell input keyevent KEYCODE_BACK
        seen=true
        echo "API 26 verified focused system $page and sent Back"
        break
      fi
    fi
    sleep 0.3
  done
  if [[ "$seen" != true ]]; then
    echo "API 26 missed focused system $page" >&2
    exit 1
  fi
done
