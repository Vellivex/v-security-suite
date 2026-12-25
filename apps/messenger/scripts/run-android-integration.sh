#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail

if [[ $# != 1 && $# != 3 && $# != 5 ]]; then
  printf '%s\n' 'Usage: bash run-android-integration.sh EVIDENCE_DIRECTORY [ARM64_APP_APK INSTRUMENTATION_APK [PREVIOUS_ARM64_APK PREVIOUS_VERSION_CODE]]' >&2
  exit 2
fi

messenger_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
suite=${MESSENGER_INTEGRATION_SUITE:-all}
case "$suite" in
  all) ;;
  attachments|attachments-extra|attachment-lifecycle|attachment-photo|attachment-folder|attachment-component|leave-hint|call-voice|call-video|call-background|call-card|call-card-denied|call-lock-opt-in|call-setup-sleep|call-lock-compact|call-lock-tall|everyday-groups|private-roster|hardened|life|nearby|standard-ui|standard-accounts|standard-upgrade|conference-capacity)
    if [[ $# != 1 ]]; then
      echo 'Focused suites require a source-built debug app and instrumentation.' >&2
      exit 2
    fi ;;
  *) echo 'Unknown Messenger integration suite.' >&2; exit 2 ;;
esac
acceptance_alpha=${MESSENGER_ACCEPTANCE_ALPHA:-alpha06}
case "$acceptance_alpha" in
  alpha05) target_app_version=5 ;;
  alpha06) target_app_version=6 ;;
  *) printf '%s\n' 'MESSENGER_ACCEPTANCE_ALPHA must be alpha05 or alpha06.' >&2; exit 2 ;;
esac
evidence_dir=$1
mkdir -p -- "$evidence_dir"
evidence_dir=$(cd -- "$evidence_dir" && pwd)

# Only the conference test needs local TLS, SFU media and a private runtime namespace.
conference_prepared=${MESSENGER_CONFERENCE_RUNTIME_DIR:-}
if [[ $suite == conference-capacity ]]; then
  source "$messenger_dir/scripts/android-conference-fixture.sh"
  if [[ -n $conference_prepared ]]; then
    conference_require_isolation
  elif [[ -n ${MESSENGER_DEBUG_APK_DIR:-} ]]; then
    echo 'Conference tests build an APK with their own temporary public test CA.' >&2
    exit 2
  fi
elif [[ -n $conference_prepared ]]; then
  echo 'A prepared conference environment may only run the conference suite.' >&2
  exit 2
fi
sdk=${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}
sdk_tools="$sdk/cmdline-tools/latest/bin"
system_image='system-images;android-35;default;x86_64'
if [[ -n $conference_prepared ]]; then
  # All downloads and assembly finished before entering the isolated namespace.
  test -x "$conference_prepared/venv/bin/python"
elif (( $# >= 3 )); then
  app_apk=$(realpath -e -- "$2")
  test_apk=$(realpath -e -- "$3")
  [[ -s "$app_apk" && -s "$test_apk" ]]
  if [[ $# == 5 ]]; then
    previous_app_apk=$(realpath -e -- "$4")
    [[ -s "$previous_app_apk" ]]
    previous_app_version=$5
    if [[ "$previous_app_version" != 2 && "$previous_app_version" != 4 && "$previous_app_version" != 5 ]] ||
       (( previous_app_version >= target_app_version )); then
      printf '%s\n' 'The upgrade source must be supported version 2, 4 or 5 and older than the selected target.' >&2
      exit 2
    fi
  fi
  system_image='system-images;android-35;google_apis;x86_64'
  "$sdk_tools/sdkmanager" --install 'platform-tools' 'emulator' "$system_image"
elif [[ -n ${MESSENGER_DEBUG_APK_DIR:-} ]]; then
  "$sdk_tools/sdkmanager" --install 'platform-tools' 'emulator' "$system_image"
else
  "$sdk_tools/sdkmanager" --install \
    'platform-tools' 'platforms;android-36' 'build-tools;35.0.0' 'build-tools;36.0.0' \
    'emulator' "$system_image"
fi
emulator="$sdk/emulator/emulator"
"$emulator" -accel-check

work_dir=$(mktemp -d)
emulator_pid=''
peer_emulator_pid=''
conference_peer_coordinator_pid=''
audio_pid=''
synapse_pid=''
conference_sfu_pid=''
conference_proxy_pid=''
adb=("$sdk/platform-tools/adb" -s emulator-5554)
stop_synapse() {
  if [[ -n "$synapse_pid" ]]; then
    kill "$synapse_pid" 2>/dev/null || true
    wait "$synapse_pid" 2>/dev/null || true
    synapse_pid=''
  fi
}
cleanup() {
  local child
  for child in "$conference_proxy_pid" "$conference_sfu_pid" "$conference_peer_coordinator_pid" "$peer_emulator_pid"; do
    if [[ -n $child ]]; then kill "$child" 2>/dev/null || true; fi
  done
  stop_synapse
  if [[ -n "$emulator_pid" ]]; then
    kill "$emulator_pid" 2>/dev/null || true
    wait "$emulator_pid" 2>/dev/null || true
  fi
  if [[ -n "$audio_pid" ]]; then
    kill "$audio_pid" 2>/dev/null || true
    wait "$audio_pid" 2>/dev/null || true
  fi
  rm -rf -- "$work_dir"
}
trap cleanup EXIT

python="${conference_prepared:-$work_dir}/venv/bin/python"
if [[ -z $conference_prepared ]]; then
  python3.12 -m venv "$work_dir/venv"
  "$python" -m pip install -r "$messenger_dir/server/requirements.txt"
  if [[ $suite == conference-capacity ]]; then
    "$python" -m pip install -r "$messenger_dir/pilots/conference/requirements.txt"
    conference_certificates "$work_dir/conference-tls"
    export ORG_GRADLE_PROJECT_messengerConferenceFixtureCa="$work_dir/conference-tls/issuer.der"
  fi
fi
if [[ $# == 1 && $suite == all ]]; then
  fixture_tool="$messenger_dir/server/tests/emergency_membership_fixture.py"
  if [[ -n ${MESSENGER_DEBUG_APK_DIR:-} ]]; then
    fixture_issuer=${MESSENGER_EMERGENCY_FIXTURE_DIR:?Prebuilt full-suite debug APKs require their matching synthetic issuer directory}
  else
    fixture_issuer="$work_dir/fixture-issuer"
    "$python" "$fixture_tool" "$fixture_issuer"
    export ORG_GRADLE_PROJECT_messengerEmergencyFixturePublic="$fixture_issuer/public"
  fi
fi
if [[ $# == 1 ]]; then
  apk_dir=${MESSENGER_DEBUG_APK_DIR:-}
  if [[ -z $apk_dir ]]; then
    (
      cd -- "$messenger_dir/android"
      ./gradlew --no-daemon --console=plain assembleDebug assembleDebugAndroidTest
    )
    apk_dir="$messenger_dir/android/app/build/outputs/apk"
  fi
  app_apk="$apk_dir/debug/app-x86_64-debug.apk"
  test_apk="$apk_dir/androidTest/debug/app-x86_64-debug-androidTest.apk"
  if [[ ! -f "$test_apk" ]]; then
    test_apk="$apk_dir/androidTest/debug/app-debug-androidTest.apk"
  fi
  test -s "$app_apk"
  test -s "$test_apk"
  if [[ $suite == all ]]; then
    issuer_asset=messenger-hardened-issuer.spki.b64
    if ! unzip -p "$app_apk" "assets/$issuer_asset" | cmp -s - "$fixture_issuer/public/$issuer_asset"; then
      echo 'The debug APK does not contain the Hardened issuer for this emergency test run.' >&2
      exit 1
    fi
  fi
fi

if [[ $suite == conference-capacity && -z $conference_prepared ]]; then
  unzip -p "$app_apk" res/raw/messenger_conference_fixture_ca.der | cmp -s - "$work_dir/conference-tls/issuer.der"
  conference_isolated_device "$(realpath -e "$0")" "$evidence_dir" "$work_dir" "$apk_dir"
  exit
fi

export ANDROID_AVD_HOME="$work_dir/avd"
mkdir -- "$ANDROID_AVD_HOME"
printf 'no\n' | "$sdk_tools/avdmanager" create avd --name vellivex-api35 --package "$system_image"
# The call and voice-note tests exercise microphone capture. Use an isolated virtual input tone and
# a separate silent output so the virtual guest can never open the operator's physical microphone.
emulator_audio=(-no-audio)
emulator_camera=()
emulator_limits=()
if [[ $suite == conference-capacity && ${MESSENGER_CONFERENCE_DEVICE_COUNT:-2} == 2 ]]; then
  emulator_limits=(-memory 2048 -cores 2)
fi
if [[ $# == 1 && ( $suite == all || $suite == call-* || $suite == everyday-groups || $suite == hardened || $suite == conference-capacity ) ]]; then
  emulator_camera=(-camera-front emulated -camera-back emulated)
fi
if [[ $# == 1 && ( $suite == all || $suite == attachments-extra || $suite == call-* || $suite == everyday-groups || $suite == hardened || $suite == conference-capacity ) ]]; then
  avd_config="$ANDROID_AVD_HOME/vellivex-api35.avd/config.ini"
  sed -i -e '/^hw.audioInput=/d' -e '/^hw.audioOutput=/d' "$avd_config"
  printf '%s\n' 'hw.audioInput=yes' 'hw.audioOutput=yes' >>"$avd_config"
  export PULSE_RUNTIME_PATH="$work_dir/pulse-runtime" PULSE_STATE_PATH="$work_dir/pulse-state"
  mkdir -m 700 "$PULSE_RUNTIME_PATH" "$PULSE_STATE_PATH"
  export PULSE_SERVER="unix:$work_dir/audio.socket" PULSE_SINK=fixture_output PULSE_SOURCE=fixture_input.monitor QEMU_AUDIO_DRV=pa
  audio_signal=(--load="module-sine sink=fixture_input frequency=660")
  if [[ $suite == conference-capacity ]]; then audio_signal=(); fi
  pulseaudio -n --daemonize=no --use-pid-file=no --exit-idle-time=-1 \
    --load="module-native-protocol-unix socket=$work_dir/audio.socket auth-anonymous=1" \
    --load="module-null-sink sink_name=fixture_output" --load="module-null-sink sink_name=fixture_input" \
    "${audio_signal[@]}" >"$work_dir/audio.log" 2>&1 &
  audio_pid=$!
  for _ in {1..50}; do
    if pactl info >/dev/null 2>&1; then break; fi
    sleep 0.1
  done
  if ! pactl list short sources | awk '$2 == "fixture_input.monitor" {found=1} END {exit !found}'; then
    tail -20 "$work_dir/audio.log" >&2
    printf '%s\n' 'The private virtual microphone did not start.' >&2
    exit 1
  fi
  # This private server exposes only the fixture's virtual devices.
  pactl set-default-source fixture_input.monitor
  [[ $(pactl get-default-source) == fixture_input.monitor ]]
  emulator_audio=(-allow-host-audio)
fi
"${adb[0]}" start-server
"$emulator" -avd vellivex-api35 -port 5554 -accel on -gpu swiftshader "${emulator_limits[@]}" \
  -no-window "${emulator_audio[@]}" "${emulator_camera[@]}" -no-snapshot -no-boot-anim >"$work_dir/emulator.log" 2>&1 &
emulator_pid=$!

boot_complete=''
boot_deadline=$((SECONDS + 240))
while (( SECONDS < boot_deadline )) && kill -0 "$emulator_pid" 2>/dev/null; do
  boot_complete=$(timeout 5 "${adb[@]}" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  if [[ "$boot_complete" == 1 ]]; then
    break
  fi
  sleep 2
done
if [[ "$boot_complete" != 1 ]]; then
  tail -80 "$work_dir/emulator.log" >&2
  printf '%s\n' 'The Android 35 emulator did not boot within four minutes.' >&2
  exit 1
fi
"${adb[@]}" shell wm dismiss-keyguard
"${adb[@]}" shell settings put global window_animation_scale 0
"${adb[@]}" shell settings put global transition_animation_scale 0
"${adb[@]}" shell settings put global animator_duration_scale 0
"${adb[@]}" shell settings put secure show_ime_with_hard_keyboard 1
"${adb[@]}" shell wm size 720x1280
"${adb[@]}" shell wm density 320

start_synapse() {
  local name=$1
  shift
  local state="$work_dir/$name"
  "$python" "$messenger_dir/server/dev_server.py" \
    --state-dir "$state" --port 8008 --mailbox-port 8025 "$@" >"$work_dir/$name.log" 2>&1 &
  synapse_pid=$!
  if ! curl --noproxy '*' --fail --silent --retry 30 --retry-connrefused --retry-delay 1 \
    --max-time 3 http://127.0.0.1:8008/_matrix/client/versions >/dev/null; then
    if [[ $suite != conference-capacity ]]; then tail -80 "$work_dir/$name.log" >&2; fi
    printf 'The local Synapse fixture did not become ready: %s\n' "$name" >&2
    return 1
  fi
  mailbox_key=$(<"$state/mailbox-key")
  test -n "$mailbox_key"
}
"${adb[@]}" reverse tcp:8008 tcp:8008
"${adb[@]}" reverse tcp:8025 tcp:8025

test_app=com.vellivex.messenger.alpha
runner="$test_app.test/androidx.test.runner.AndroidJUnitRunner"

verify_installed_arm64() {
  local version=$1
  local package_report
  package_report=$("${adb[@]}" shell dumpsys package "$test_app" | tr -d '\r')
  grep -Eq '^[[:space:]]*primaryCpuAbi=arm64-v8a[[:space:]]*$' <<< "$package_report"
  grep -Eq "^[[:space:]]*versionCode=$version([[:space:]]|$)" <<< "$package_report"
  printf '%s versionCode=%s primaryCpuAbi=arm64-v8a\n' "$test_app" "$version" | tee -a "$evidence_dir/translation.txt"
}

if (( $# >= 3 )); then
  native_bridge=$("${adb[@]}" shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')
  supported_abis=$("${adb[@]}" shell getprop ro.product.cpu.abilist | tr -d '\r')
  if [[ -z "$native_bridge" || "$native_bridge" == 0 || ",$supported_abis," != *,arm64-v8a,* ]]; then
    printf '%s\n' 'The Android emulator does not advertise ARM64 translation.' >&2
    exit 1
  fi
  printf 'Android 35 x86_64 native bridge: %s\nSupported ABIs: %s\n' \
    "$native_bridge" "$supported_abis" | tee "$evidence_dir/translation.txt"
  if [[ $# == 5 ]]; then
    "${adb[@]}" install -t --abi arm64-v8a "$previous_app_apk"
    verify_installed_arm64 "$previous_app_version"
  else
    "${adb[@]}" install -t --abi arm64-v8a "$app_apk"
    verify_installed_arm64 "$target_app_version"
  fi
elif [[ $suite == standard-upgrade ]]; then
  upgrade_source=${MESSENGER_UPGRADE_SOURCE:-22}
  case "$upgrade_source" in
    22|23|24|25|26|27|28|29|30|31|32|33|34|35|36|37|38|39|40|41|42|43|44|45) ;;
    *) echo 'Choose an upgrade source from Alpha 22 through Alpha 45.' >&2; exit 2 ;;
  esac
  previous_app_apk=$(realpath -e -- "${MESSENGER_PREVIOUS_DEBUG_APK:?Supply the source-built previous debug APK}")
  "${adb[@]}" install -t "$previous_app_apk"
else
  "${adb[@]}" install -t "$app_apk"
fi
"${adb[@]}" install -t "$test_apk"

# Generate only synthetic test media, then deliver it to the test app's private data directory.
stage_media_open_fixture() {
  local clip fixture_dir="$work_dir/media-open-clips"
  mkdir -p "$fixture_dir" || return 1
  ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=440:duration=4' \
    -c:a aac -b:a 32k -movflags +faststart "$fixture_dir/voice.m4a" || return 1
  ffmpeg -nostdin -v error -f lavfi -i 'color=c=blue:s=96x64:r=8:d=4' \
    -c:v libx264 -preset ultrafast -profile:v baseline -pix_fmt yuv420p -movflags +faststart "$fixture_dir/video.mp4" || return 1
  "${adb[@]}" shell run-as "$test_app" mkdir -p no_backup/media-open-fixture || return 1
  for clip in voice.m4a video.mp4; do
    "${adb[@]}" shell -T run-as "$test_app" sh -c "'cat > no_backup/media-open-fixture/$clip'" < "$fixture_dir/$clip" || return 1
    test "$(sha256sum "$fixture_dir/$clip" | cut -d' ' -f1)" = \
      "$("${adb[@]}" shell run-as "$test_app" sha256sum "no_backup/media-open-fixture/$clip" | cut -d' ' -f1)" || return 1
  done
}

instrumentation_output() {
  if [[ $1 != MessengerPrivateRosterSynapseTest && $1 != MessengerSealedSynapseTest && $1 != MessengerProfileLifecycleTest ]]; then
    cat
    return
  fi
  # A Compose failure can print the entire screen. Preserve runner verdicts
  # and source locations without exporting synthetic identities or messages.
  awk '
    /^INSTRUMENTATION_(STATUS_)?CODE: -?[0-9]+$/ || /^OK \([1-9][0-9]* tests?\)$/ || /^FAILURES!!!$/ { print; next }
    match($0, /Messenger((PrivateRoster|Sealed)Synapse|ProfileLifecycle)Test[.]kt:[0-9]+/) && n++ < 4 {
      print "Android test location " substr($0, RSTART, RLENGTH)
    }
  '
}

run_instrumentation() {
  local test_class=$1
  shift
  local result="$evidence_dir/$test_class.log"
  if ! timeout 8m "${adb[@]}" shell am instrument -w -r \
    -e class "com.vellivex.messenger.$test_class" -e disableAnalytics true "$@" "$runner" \
    | tr -d '\r' | instrumentation_output "$test_class" | tee "$result"; then
    printf 'Android instrumentation did not complete: %s\n' "$test_class" >&2
    return 1
  fi
  # The shell command can exit zero even if the runner ignored or failed a test.
  if ! grep -Fqx 'INSTRUMENTATION_STATUS_CODE: 0' "$result" ||
     ! grep -Fqx 'INSTRUMENTATION_CODE: -1' "$result" ||
     ! grep -Eq '^OK \([1-9][0-9]* tests?\)$' "$result" ||
     grep -Eq '^INSTRUMENTATION_STATUS_CODE: -[0-9]+$' "$result"; then
    printf 'Android test did not run successfully: %s\n' "$test_class" >&2
    return 1
  fi
}

run_private_roster() {
  # A fresh Synapse database lets us check all membership events, including
  # short-lived invitations which disappear from the client after a sync.
  local report="$evidence_dir/PrivateRosterServer.log" marker=cache/private-roster-test.json failure=''
  : > "$report" || return 1
  if ! "$python" "$messenger_dir/scripts/tests/test-private-roster.py" >/dev/null 2>&1; then
    failure='Server inspection self-tests failed'
  elif ! "${adb[@]}" shell run-as "$test_app" rm -f "$marker" >/dev/null 2>&1; then
    failure='Cannot access the installed debug application cache'
  elif start_synapse private-roster >/dev/null 2>&1; then
    run_instrumentation MessengerPrivateRosterSynapseTest -e messengerMailboxKey "$mailbox_key" 2>/dev/null ||
      failure='The Android private group scenario did not pass'
  else
    failure='The disposable server did not start'
  fi
  stop_synapse
  if [[ -z $failure ]]; then
    # targetContext.cacheDir and run-as both use the app, never its .test runner.
    if ! "${adb[@]}" exec-out run-as "$test_app" cat "$marker" 2>/dev/null |
      "$python" "$messenger_dir/scripts/check-private-roster.py" "$work_dir/private-roster/homeserver.sqlite" > "$report" 2>/dev/null; then
      failure='Android evidence or server state failed validation'
    elif ! grep -q '^PASS three direct rooms,' "$report"; then
      failure='Server inspection did not produce a passing result'
    fi
  fi
  if ! "${adb[@]}" shell run-as "$test_app" rm -f "$marker" >/dev/null 2>&1; then
    failure='Could not clear the test marker from the debug application cache'
  fi
  if [[ -n $failure ]]; then
    if ! grep -q '^FAIL ' "$report"; then printf 'FAIL %s\n' "$failure" > "$report"; fi
    cat "$report" >&2
    return 1
  fi
  cat "$report"
}

run_additional_attachment_send() {
  local permission
  for permission in READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_VISUAL_USER_SELECTED RECORD_AUDIO; do
    "${adb[@]}" shell pm revoke "$test_app" "android.permission.$permission" || return 1
    "${adb[@]}" shell pm clear-permission-flags "$test_app" "android.permission.$permission" user-set user-fixed || return 1
  done
  run_instrumentation MessengerAdditionalAttachmentSendTest -e messengerMailboxKey "$mailbox_key"
}

run_incoming_call() {
  local mode=$1 method result=0
  case "$mode" in
    call-voice) method=voiceCanBeAnsweredFromInboxAndExchangesAudio ;;
    call-video) method=videoCanBeAnsweredFromInboxAndExchangesVideo ;;
    call-lock-opt-in) method=notificationAnswerWithOptInKeepsMessengerLocked ;;
    call-setup-sleep) method=screenOffBeforeConnectionKeepsVideoCallAudio ;;
    call-background) method=notificationAnswerWaitsForPinAndDeclineEndsTheCall ;;
    call-card|call-card-denied) method=notificationRowOpensRingingScreenAndAnswerRespectsPin ;;
    *) return 2 ;;
  esac
  if [[ $mode == call-background || $mode == call-card* || $mode == call-lock-opt-in ]]; then
    [[ "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || return 1
    # A fresh system image can still suppress ordinary apps' notifications during setup.
    local provisioned setup zen
    provisioned=$("${adb[@]}" shell settings get global device_provisioned | tr -d '\r')
    setup=$("${adb[@]}" shell settings get secure user_setup_complete | tr -d '\r')
    zen=$("${adb[@]}" shell settings get global zen_mode | tr -d '\r')
    printf 'Before call fixture: device_provisioned=%s user_setup_complete=%s zen_mode=%s\n' "$provisioned" "$setup" "$zen"
    "${adb[@]}" shell settings put global device_provisioned 1 || return 1
    "${adb[@]}" shell settings put secure user_setup_complete 1 || return 1
    if [[ $zen =~ ^[1-9][0-9]*$ ]]; then
      "${adb[@]}" shell cmd notification set_dnd all || return 1
    fi
    [[ "$("${adb[@]}" shell settings get global device_provisioned | tr -d '\r')" == 1 &&
       "$("${adb[@]}" shell settings get secure user_setup_complete | tr -d '\r')" == 1 ]] || return 1
  fi
  local extra=()
  if [[ $mode == call-card-denied ]]; then
    "${adb[@]}" shell cmd appops set "$test_app" USE_FULL_SCREEN_INTENT deny || return 1
    extra=(-e messengerDenyFullScreen true)
  fi
  if start_synapse "$mode"; then
    run_instrumentation "MessengerIncomingCallTest#$method" -e messengerMailboxKey "$mailbox_key" "${extra[@]}" || result=1
  else
    result=1
  fi
  if [[ $mode == call-background && $result != 0 ]] && command -v tesseract >/dev/null; then
    # Only the failed synthetic shade test writes this screenshot. Keep it on this runner.
    local shade_image="$work_dir/failed-call-shade.png"
    if "${adb[@]}" exec-out run-as "$test_app" cat cache/synthetic-call-shade.png >"$shade_image" &&
       [[ "$(file -b --mime-type "$shade_image")" == image/png ]]; then
      tesseract "$shade_image" stdout --psm 11 tsv 2>/dev/null | awk -F '	' '
        tolower($12) ~ /^(vellivex|caller|incoming|answer|decline|silent|connected|notification|notifications|alerts|call|voice)$/ {
          print "Android shade pixels:", tolower($12), "left=" $7, "top=" $8, "width=" $9, "height=" $10
        }' || true
    fi
    rm -f "$shade_image"
    "${adb[@]}" shell run-as "$test_app" rm -f cache/synthetic-call-shade.png || true
  fi
  stop_synapse
  if [[ $mode == call-card-denied ]]; then
    "${adb[@]}" shell cmd appops set "$test_app" USE_FULL_SCREEN_INTENT default || result=1
  fi
  return "$result"
}

run_profile_test() {
  local tool="$messenger_dir/server/tests/profile_device_fixture.py"
  local state="$work_dir/rotate" issuer result=1
  if start_synapse rotate --profile-device-fixture > /dev/null 2>&1 &&
     "$python" "$tool" seed "$state" &&
     issuer=$(<"$state/fixture-issuer/public/messenger-hardened-issuer.spki.b64") &&
     [[ $issuer =~ ^[A-Za-z0-9+/]{122}==$ ]] &&
     run_instrumentation MessengerProfileLifecycleTest -e messengerMailboxKey "$mailbox_key" \
        -e messengerProfileTestIssuer "$issuer" &&
     "$python" "$tool" verify "$state" | tee "$evidence_dir/MessengerProfileLinked.log" &&
     grep -Fqx 'Linked profile retired and replacement isolated' "$evidence_dir/MessengerProfileLinked.log"; then
    result=0
  fi
  stop_synapse
  unset mailbox_key
  return "$result"
}

run_life_tests() {
  local failed=0 class
  for class in MessengerScreenGuardUiTest MessengerCallPrivacyUiTest MessengerIdentityReviewUiTest; do
    run_instrumentation "$class" || failed=1
  done
  run_instrumentation MessengerFixtureReadinessTest || failed=1
  run_instrumentation MessengerPreCallUiTest || failed=1
  run_profile_test || failed=1
  run_instrumentation MessengerErasureTransportTest || failed=1
  for class in MessengerLifeDeviceTest MessengerTogetherUiTest MessengerDayPlannerUiTest MessengerOfficeDeviceTest MessengerOfficeUiTest MessengerArcadeDeviceTest; do
    run_instrumentation "$class" || failed=1
  done
  return "$failed"
}

run_hardened_tests() {
  run_instrumentation VGuardScreenTest || return 1
  run_instrumentation VGuardSettingsStepsUiTest || return 1
  run_instrumentation VGuardIntegrityDeviceTest || return 1
  run_instrumentation VGuardFeedDeviceTest || return 1
  run_instrumentation VGuardDomainUiTest || return 1
  run_instrumentation MessengerSecureKeyboardTest || return 1
  run_instrumentation MessengerPrivacyDeviceTest || return 1
  run_instrumentation MessengerVideoCompressionTest || return 1
  local kdir="$messenger_dir/android/keyboard/build/outputs/apk" klog="$evidence_dir/KeyboardPrivacyTest.log"
  "${adb[@]}" install -t "$kdir/debug/keyboard-debug.apk" || return 1
  "${adb[@]}" install -t "$kdir/androidTest/debug/keyboard-debug-androidTest.apk" || return 1
  timeout 4m "${adb[@]}" shell am instrument -w -r -e disableAnalytics true \
    -e class com.vellivex.keyboard.KeyboardPrivacyTest com.vellivex.keyboard.test/androidx.test.runner.AndroidJUnitRunner \
    | tr -d '\r' | instrumentation_output KeyboardPrivacyTest | tee "$klog" || return 1
  grep -Fqx 'INSTRUMENTATION_STATUS_CODE: 0' "$klog" &&
    grep -Fqx 'INSTRUMENTATION_CODE: -1' "$klog" &&
    grep -Eq '^OK \([1-9][0-9]* tests?\)$' "$klog" &&
    ! grep -Eq '^INSTRUMENTATION_STATUS_CODE: -[0-9]+$' "$klog" || return 1
  # Exercise both creation and teardown on repeated independent instrumentation runs.
  run_instrumentation MessengerVaultUiTest || return 1
  cp "$evidence_dir/MessengerVaultUiTest.log" "$evidence_dir/VaultFirstPass.log" || return 1
  run_instrumentation MessengerVaultUiTest || return 1
  run_instrumentation MessengerVaultInteropTest || return 1
  run_instrumentation MessengerToolProfileTest || return 1
  run_instrumentation 'MessengerToolProfileRestartTest#retireRealProfile' || return 1
  "${adb[@]}" shell am force-stop "$test_app" || return 1
  run_instrumentation 'MessengerToolProfileRestartTest#verifyColdPhysicalCleanup' || return 1
  run_instrumentation MessengerHostedToolsTest
}

case "$suite" in
  private-roster)
    run_private_roster
    exit ;;
  conference-capacity)
    run_conference_device
    exit ;;
  standard-ui)
    run_instrumentation MessengerSavedSessionTest
    run_instrumentation MessengerSharingResetTest
    run_instrumentation MessengerConferenceTest
    run_instrumentation MessengerGroupUiTest
    run_instrumentation MessengerContactCodeReviewTest
    run_instrumentation MessengerContactDirectoryUiTest
    run_instrumentation MessengerOpeningTextUiTest
    run_instrumentation MessengerChatLayoutTest
    run_instrumentation MessengerSwipeReplyTest
    run_instrumentation MessengerInboxSelectionTest
    run_instrumentation MessengerQuietHoursUiTest
    run_instrumentation MessengerTextDraftUiTest
    run_instrumentation MessengerChatSearchUiTest
    run_instrumentation MessengerNotificationPreferencesTest
    run_instrumentation MessengerLocationUiTest
    run_instrumentation MessengerPollUiTest
    run_instrumentation MessengerCreativeMediaTest
    run_instrumentation MessengerPhotoBatchDeviceTest
    run_instrumentation MessengerScheduledStorageTest
    run_instrumentation MessengerHistoryScheduleTest
    run_instrumentation MessengerRestoredChatControlsTest
    run_instrumentation MessengerAppLockStoreTest
    run_instrumentation MessengerAppLockFlowTest
    run_instrumentation MessengerAppLockSettingsFlowTest
    run_instrumentation MessengerEmergencyUiTest
    run_instrumentation MessengerErasureTransportTest
# Only the offline Compose fixture can supply files in this folder.
    mkdir -p "$evidence_dir/layouts"
    for width in 320 390; do
      "${adb[@]}" shell wm size "$((width*2))x$((width*4))"
      "${adb[@]}" shell wm density 320
      sleep 2
      run_instrumentation 'MessengerVisualTest#phoneLayoutReview' -e visualWidth "$width"
      mv "$evidence_dir/MessengerVisualTest#phoneLayoutReview.log" "$evidence_dir/visual-$width.log"
      for screen in lock large-lock welcome inbox chat; do
        image="$screen-$width.png"
        "${adb[@]}" exec-out run-as "$test_app" cat "no_backup/design-review/$image" > "$evidence_dir/layouts/$image"
        python3 -IB - "$evidence_dir/layouts/$image" "$width" <<'DISPLAY'
from pathlib import Path
import sys,struct
data=Path(sys.argv[1]).read_bytes()
assert data[:8]==b"\x89PNG\r\n\x1a\n" and len(data)>1000
width,height=struct.unpack(">II",data[16:24])
assert width==int(sys.argv[2])*2 and height>width
DISPLAY
      done
    done
    exit ;;
  standard-accounts)
    # Record each class independently. A single failure must not hide results from other accounts.
    results=0
    for suite_class in MessengerAutomaticSynapseTest MessengerSealedArchiveDeviceTest MessengerSealedSynapseTest MessengerLocalSynapseTest MessengerSafetyTest MessengerIncomingTimerTest MessengerSharedTimerSynapseTest MessengerPersonalInboxTest \
      MessengerDeviceDeliverySynapseTest MessengerHistoryIntegrationTest MessengerLinkedDevicesTest; do
      start_synapse "$suite_class"
      run_instrumentation "$suite_class" -e messengerMailboxKey "$mailbox_key" || results=1
      stop_synapse
    done
    exit "$results" ;;
  standard-upgrade)
    start_synapse upgrade
    run_instrumentation MessengerOnboardingFlowTest -e messengerMailboxKey "$mailbox_key" -e messengerUpgradeSeedVersion "$upgrade_source"
    "${adb[@]}" shell am force-stop "$test_app"
    "${adb[@]}" install -r -t "$app_apk"
    run_instrumentation MessengerOnboardingRestartTest -e messengerUiRestart true -e messengerUpgradeFromVersion "$upgrade_source" -e messengerUpgradeTargetVersion 49
    exit ;;
  everyday-groups)
    # Isolated homeservers allow the remaining cases to report even when an earlier case fails.
    results=0
    run_instrumentation MessengerAutomaticDeviceTest || results=1
    run_instrumentation MessengerAutomaticHistoryDeviceTest || results=1
    run_instrumentation MessengerProtectedMediaDeviceTest || results=1
    run_instrumentation MessengerAutomaticGroupDeviceTest || results=1
    start_synapse contacts
    run_instrumentation MessengerContactDirectorySynapseTest -e messengerMailboxKey "$mailbox_key" || results=1
    stop_synapse
    start_synapse host-call
    run_instrumentation MessengerHostCallSynapseTest -e messengerMailboxKey "$mailbox_key" || results=1
    stop_synapse
    start_synapse groups --group-call-pilot
    run_instrumentation MessengerGroupSynapseTest -e messengerMailboxKey "$mailbox_key" || results=1
    exit "$results" ;;
  life)
    run_life_tests
    exit ;;
  hardened)
    run_hardened_tests
    exit ;;
  nearby)
    run_instrumentation MessengerNearbyTextTest
    run_instrumentation MessengerNearbyRelayWireTest
    run_instrumentation MessengerRelayCustodyTest
    node "$messenger_dir/scripts/check-nearby-relay-vault.mjs" "$runner" "${adb[@]}"
    exit ;;
  call-lock-compact|call-lock-tall)
    [[ "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || exit 1
    if [[ $suite == call-lock-tall ]]; then
      size=864x1920 density=336
    else
      size=720x1280 density=320
    fi
    "${adb[@]}" shell wm size "$size"
    "${adb[@]}" shell wm density "$density"
    # The final line reports the active override, or the hardware value if they match.
    observed_size=$("${adb[@]}" shell wm size | tr -d '\r' | tail -1)
    observed_density=$("${adb[@]}" shell wm density | tr -d '\r' | tail -1)
    printf '%s\n' "$observed_size" "$observed_density"
    [[ $observed_size == "Override size: $size" || $observed_size == "Physical size: $size" ]]
    [[ $observed_density == "Override density: $density" || $observed_density == "Physical density: $density" ]]
    result=0
    for mode in call-background call-card call-card-denied; do
      echo "Exercising $mode"
      run_incoming_call "$mode" || result=1
      # The two notification-row scenarios call the same method. Retain both results.
      if [[ $mode == call-card* ]]; then
        report="$evidence_dir/MessengerIncomingCallTest#notificationRowOpensRingingScreenAndAnswerRespectsPin.log"
        if [[ -f $report ]]; then mv "$report" "$evidence_dir/$mode.log"; else result=1; fi
      fi
    done
    run_instrumentation 'MessengerNotificationPreferencesTest#lockedCallActionsArePrivateAndAnExternalIntentCannotAnswer' || result=1
    exit "$result" ;;
  call-voice|call-video|call-background|call-card|call-card-denied|call-lock-opt-in|call-setup-sleep)
    result=0
    if [[ $suite == call-voice ]]; then
      "${adb[@]}" shell pm revoke "$test_app" android.permission.RECORD_AUDIO
      "${adb[@]}" shell pm clear-permission-flags "$test_app" android.permission.RECORD_AUDIO user-set user-fixed
    fi
    run_incoming_call "$suite" || result=1
    if [[ $suite == call-background ]]; then
      run_instrumentation 'MessengerNotificationPreferencesTest#lockedCallActionsArePrivateAndAnExternalIntentCannotAnswer' || result=1
    fi
    exit "$result" ;;
  attachment-component)
    run_instrumentation MessengerVideoCompressionTest
    run_instrumentation MessengerAttachmentGalleryTest
    exit ;;
  attachments-extra)
    start_synapse additional-send
    stage_media_open_fixture
    run_additional_attachment_send
    exit ;;
  leave-hint)
    run_instrumentation 'MessengerAppLockFlowTest#userLeaveHintAndPartialPauseKeepUnlockedContent'
    exit ;;
  attachments|attachment-lifecycle|attachment-photo|attachment-folder)
    result=0
    if [[ $suite == attachments || $suite == attachment-photo ]]; then
      start_synapse gallery-send
      run_instrumentation 'MessengerLockedMediaOpenTest#grantedGalleryPhotoReachesSecondAccountWithOnePinUnlock' \
        -e messengerMailboxKey "$mailbox_key" || result=1
      stop_synapse
    fi
    if [[ $suite == attachments || $suite == attachment-folder ]]; then
      start_synapse folder-send
      run_instrumentation 'MessengerLockedMediaOpenTest#selectedFolderStaysInTheUnlockedChatAndHomeRelocks' \
        -e messengerMailboxKey "$mailbox_key" || result=1
      stop_synapse
    fi
    if [[ $suite == attachments || $suite == attachment-lifecycle ]]; then
      run_instrumentation MessengerAppLockFlowTest || result=1
      run_instrumentation MessengerAttachmentGalleryTest || result=1
    fi
    exit "$result" ;;
esac

if [[ $# == 5 ]]; then
  start_synapse upgrade
  run_instrumentation MessengerOnboardingFlowTest -e messengerMailboxKey "$mailbox_key" \
    -e messengerUpgradeSeedVersion "$previous_app_version"
  unset mailbox_key
  "${adb[@]}" shell am force-stop "$test_app"
  "${adb[@]}" install -r -t --abi arm64-v8a "$app_apk"
  verify_installed_arm64 "$target_app_version"
  run_instrumentation MessengerOnboardingRestartTest -e messengerUiRestart true \
    -e messengerUpgradeFromVersion "$previous_app_version" -e messengerUpgradeTargetVersion "$target_app_version"
  exit
fi

overall_status=0
# Old signed-APK acceptance pairs predate the HTTPS and saved-session classes.
# The default source CI must always run both regressions; historical frozen
# Alpha05/06 APK pairs retain their original tests and are not replaced.
if [[ $# == 1 ]]; then
  run_instrumentation MessengerProductionHttpsTest || overall_status=1
fi
run_instrumentation MessengerChatLayoutTest || overall_status=1
run_instrumentation MessengerSwipeReplyTest || overall_status=1
run_instrumentation MessengerInboxSelectionTest || overall_status=1
run_instrumentation MessengerQuietHoursUiTest || overall_status=1
run_instrumentation MessengerTextDraftUiTest || overall_status=1
run_instrumentation MessengerOnboardingSmokeTest || overall_status=1
if [[ $# == 1 ]]; then
  run_instrumentation MessengerVideoCompressionTest || overall_status=1
  run_instrumentation MessengerMediaUiTest || overall_status=1
  run_instrumentation MessengerAttachmentGalleryTest || overall_status=1
  run_instrumentation MessengerNearbyTextTest || overall_status=1
  run_instrumentation MessengerNearbyRelayWireTest || overall_status=1
  run_instrumentation MessengerRelayCustodyTest || overall_status=1
  node "$messenger_dir/scripts/check-nearby-relay-vault.mjs" "$runner" "${adb[@]}" || overall_status=1
  run_instrumentation MessengerCipherRelayTest || overall_status=1
  run_instrumentation MessengerNotificationPreferencesTest || overall_status=1
  run_hardened_tests || overall_status=1
  run_life_tests || overall_status=1
  run_instrumentation MessengerCallWebViewTest || overall_status=1
  run_instrumentation MessengerConferenceTest || overall_status=1
  run_instrumentation MessengerGroupUiTest || overall_status=1
  run_instrumentation MessengerContactCodeReviewTest || overall_status=1
  run_instrumentation MessengerRestoredChatControlsTest || overall_status=1
  run_instrumentation MessengerContactDirectoryUiTest || overall_status=1
  run_instrumentation MessengerOpeningTextUiTest || overall_status=1
  run_instrumentation MessengerSavedSessionTest || overall_status=1
  run_instrumentation MessengerSharingResetTest || overall_status=1
  run_instrumentation MessengerAppLockStoreTest || overall_status=1
  run_instrumentation MessengerAppLockFlowTest || overall_status=1
  run_instrumentation MessengerAppLockSettingsFlowTest || overall_status=1
  run_instrumentation MessengerEmergencyUiTest || overall_status=1
  run_instrumentation MessengerErasureTransportTest || overall_status=1
fi
start_synapse core
run_instrumentation MessengerLocalSynapseTest -e messengerMailboxKey "$mailbox_key" || overall_status=1
# The core fixture uses six OTP requests from one address, the server's minute budget.
stop_synapse
if [[ $# == 1 ]]; then
  for mode in call-voice call-video call-background call-card call-card-denied; do
    run_incoming_call "$mode" || overall_status=1
  done
  start_synapse groups --group-call-pilot
  run_instrumentation MessengerGroupSynapseTest -e messengerMailboxKey "$mailbox_key" || overall_status=1
  stop_synapse
  run_private_roster || overall_status=1
  start_synapse additional-send
  if stage_media_open_fixture; then
    run_additional_attachment_send || overall_status=1
  else
    overall_status=1
  fi
  stop_synapse
  start_synapse media-open
  "${adb[@]}" shell svc data enable
  "${adb[@]}" shell svc wifi disable
  run_instrumentation MessengerLockedMediaOpenTest -e messengerMailboxKey "$mailbox_key" || overall_status=1
  "${adb[@]}" shell svc wifi enable
  stop_synapse
fi
start_synapse onboarding
if ! run_instrumentation MessengerOnboardingFlowTest -e messengerMailboxKey "$mailbox_key"; then
  overall_status=1
elif ! "${adb[@]}" shell am force-stop "$test_app"; then
  overall_status=1
else
  run_instrumentation MessengerOnboardingRestartTest -e messengerUiRestart true || overall_status=1
fi
unset mailbox_key

screenshot=vellivex-alpha-onboarding.png
screenshot_source="/sdcard/Android/data/$test_app/files/$screenshot"
if ! "${adb[@]}" pull "$screenshot_source" "$evidence_dir/$screenshot"; then
  "${adb[@]}" exec-out run-as "$test_app" cat "$screenshot_source" >"$evidence_dir/$screenshot" || overall_status=1
fi
if [[ "$(file -b --mime-type "$evidence_dir/$screenshot")" != image/png ]]; then
  overall_status=1
fi
if [[ $# == 1 ]]; then
  stop_synapse
  # This phase owns cleared app data and a fresh loopback database. Earlier failures stay recorded.
  [[ "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
  [[ "$("${adb[@]}" shell pm clear "$test_app" | tr -d '\r')" == Success ]]
  start_synapse emergency
  run_instrumentation 'MessengerEmergencyDeviceTest#seedOwnedFixtureChat' \
    -e messengerEmergencyFixture isolated -e messengerMailboxKey "$mailbox_key"
  "$python" "$fixture_tool" "$fixture_issuer" --state "$work_dir/emergency" --email erase-owner@example.test
  run_instrumentation 'MessengerEmergencyDeviceTest#enrollOwnedFixture' \
    -e messengerEmergencyFixture isolated -e messengerMailboxKey "$mailbox_key"
  unset mailbox_key
  "${adb[@]}" reverse --remove tcp:8008
  "${adb[@]}" shell svc wifi disable
  "${adb[@]}" shell svc data disable
  "$python" "$messenger_dir/scripts/check-emergency-uninstall.py" "${adb[0]}" --trigger-offline \
    | tee "$evidence_dir/MessengerEmergencyUninstall.log"
  run_instrumentation 'MessengerEmergencyDeviceTest#offlineEmergencyDataCannotBeRestored' \
    -e messengerEmergencyFixture isolated
  # Instrumentation teardown stops its target. Cold-launch the real app offline and
  # leave it on Home, so reconnection exercises normal background scheduling.
  "${adb[@]}" shell am force-stop "$test_app"
  "${adb[@]}" shell am start -W -n "$test_app/com.vellivex.messenger.MainActivity" >/dev/null
  "$python" "$messenger_dir/scripts/check-emergency-uninstall.py" "${adb[0]}" --pending-offline \
    | tee -a "$evidence_dir/MessengerEmergencyUninstall.log"
  "${adb[@]}" shell input keyevent KEYCODE_HOME
  "${adb[@]}" reverse tcp:8008 tcp:8008
  "${adb[@]}" shell svc data enable
  "${adb[@]}" shell svc wifi enable
  "$python" "$messenger_dir/scripts/check-emergency-uninstall.py" "${adb[0]}" "$work_dir/emergency/homeserver.sqlite" \
    | tee -a "$evidence_dir/MessengerEmergencyUninstall.log"
fi
exit "$overall_status"
