#!/usr/bin/env bash
set -euo pipefail
old=${1:?previous APK required}
new=${2:?new APK required}
sdk=${ANDROID_HOME:?Android SDK required}
tools="$sdk/cmdline-tools/latest/bin"
adb=("$sdk/platform-tools/adb" -s emulator-5554)
app=com.vellivex.messenger.alpha
image='system-images;android-35;google_apis;x86_64'
export ANDROID_AVD_HOME="$RUNNER_TEMP/release-avd"
mkdir -p "$ANDROID_AVD_HOME"
"$tools/sdkmanager" --install 'emulator' 'platform-tools' "$image"
if [[ ! -w /dev/kvm ]]; then sudo setfacl -m "u:$(id -un):rw" /dev/kvm; fi
printf 'no\n' | "$tools/avdmanager" create avd --name release-upgrade --package "$image"
"$sdk/emulator/emulator" -avd release-upgrade -port 5554 -accel on -gpu swiftshader -memory 2048 -cores 2 \
  -no-window -no-audio -no-snapshot -no-boot-anim >"$RUNNER_TEMP/release-emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT
booted=
for attempt in {1..180}; do
  booted=$(timeout 5 "${adb[@]}" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  [[ "$booted" != 1 ]] || break
  kill -0 "$emulator_pid"
  sleep 2
done
[[ "$booted" == 1 ]]
[[ "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$("${adb[@]}" shell am get-current-user | tr -d '\r')" == 0 ]]
"${adb[@]}" shell input keyevent KEYCODE_WAKEUP
"${adb[@]}" shell wm dismiss-keyguard
"${adb[@]}" install "$old"
prior=$("${adb[@]}" shell dumpsys package "$app" | tr -d '\r')
grep -q 'versionCode=59 ' <<< "$prior"
first_install=$(sed -n 's/^[[:space:]]*firstInstallTime=//p' <<< "$prior" | head -1)
uid=$("${adb[@]}" shell pm list packages -U "$app" | tr -d '\r')
[[ -n "$first_install" && "$uid" == *"uid:"* ]]
"${adb[@]}" shell am start -W -n "$app/com.vellivex.messenger.MainActivity" | tee "$RUNNER_TEMP/before-update.txt"
grep -q 'Status: ok' "$RUNNER_TEMP/before-update.txt"
"${adb[@]}" install -r "$new"
current=$("${adb[@]}" shell dumpsys package "$app" | tr -d '\r')
grep -q 'versionCode=60 ' <<< "$current"
grep -Fq "firstInstallTime=$first_install" <<< "$current"
[[ "$uid" == "$("${adb[@]}" shell pm list packages -U "$app" | tr -d '\r')" ]]
"${adb[@]}" shell am force-stop "$app"
"${adb[@]}" shell am start -W -n "$app/com.vellivex.messenger.MainActivity" | tee "$RUNNER_TEMP/after-update.txt"
grep -q 'Status: ok' "$RUNNER_TEMP/after-update.txt"
"${adb[@]}" shell pidof "$app"
echo 'The public Alpha59 upgraded in place to Alpha60 and launched. Android retained the app UID and first-install time.'
