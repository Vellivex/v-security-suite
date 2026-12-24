#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Sourced by the Android integration runner; all state and raw logs are disposable.

conference_certificates() {
  local tls="$1"
  mkdir -m 700 "$tls"
  (
    umask 077
    cd -- "$tls"
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -sha256 -subj '/CN=Vellivex disposable conference root' \
      -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
      -keyout issuer.key -out issuer.pem >openssl.log 2>&1
    openssl req -new -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr >>openssl.log 2>&1
    printf '%s\n' 'basicConstraints=critical,CA:FALSE' 'keyUsage=critical,digitalSignature,keyEncipherment' \
      'extendedKeyUsage=serverAuth' 'subjectAltName=DNS:localhost' >server.ext
    openssl x509 -req -days 2 -sha256 -CA issuer.pem -CAkey issuer.key -CAcreateserial \
      -in server.csr -extfile server.ext -out server.pem >>openssl.log 2>&1
    openssl verify -CAfile issuer.pem -verify_hostname localhost server.pem >/dev/null
    openssl x509 -in issuer.pem -outform DER -out issuer.der
    rm -- issuer.key server.csr
  )
}

conference_isolated_device() {
  local script=$1 evidence=$2 temporary=$3 apks=$4 uid gid
  uid=$(id -u)
  gid=$(id -g)
  [[ -x ${LIVEKIT_SERVER:?Set LIVEKIT_SERVER to the verified 1.13.11 binary} ]]
  [[ -x ${CADDY_BIN:?Set CADDY_BIN to the verified 2.11.9 binary} ]]
  "$LIVEKIT_SERVER" --version | grep -F '1.13.11' >/dev/null
  "$CADDY_BIN" version | grep -E '^v2\.11\.9([[:space:]]|$)' >/dev/null
  mkdir -m 700 "$temporary/device-home"
  # Build/download first. The entire runtime (including ADB, the emulator,
  # both media endpoints and all ICE sockets) shares a new loopback-only netns.
  # Its PID namespace disposes background children even on timeout.
  sudo -n unshare --net --pid --fork --kill-child --mount-proc /bin/bash -euc '
    ip link set lo up
    uid=$1; gid=$2; shift 2
    exec setpriv --reuid "$uid" --regid "$gid" --init-groups --no-new-privs "$@"
  ' -- "$uid" "$gid" /usr/bin/env -i HOME="$temporary/device-home" PATH="$PATH" LANG=C.UTF-8 \
      ANDROID_HOME="$sdk" JAVA_HOME="${JAVA_HOME:-}" ANDROID_SDK_ROOT="$sdk" \
      MESSENGER_INTEGRATION_SUITE=conference-capacity MESSENGER_CONFERENCE_RUNTIME_DIR="$temporary" \
      MESSENGER_CONFERENCE_DEVICE_COUNT="${MESSENGER_CONFERENCE_DEVICE_COUNT:-2}" \
      MESSENGER_VOLATILE_CONFERENCE="${MESSENGER_VOLATILE_CONFERENCE:-false}" \
      MESSENGER_DEBUG_APK_DIR="$apks" CADDY_BIN="$CADDY_BIN" LIVEKIT_SERVER="$LIVEKIT_SERVER" \
      /bin/bash "$script" "$evidence"
}

conference_require_isolation() {
  local interfaces
  interfaces=$(ip -o link show | awk -F': ' '{print $2}')
  if [[ $interfaces != lo || -n $(ip -4 route show default) || -n $(ip -6 route show default) ]]; then
    echo 'The Android conference fixture requires its private loopback-only runtime.' >&2
    return 1
  fi
}

start_conference() {
  conference_require_isolation
  local state="$work_dir/conference-runtime" tls="$conference_prepared/conference-tls" pilots="$messenger_dir/pilots/conference"
  mkdir -m 700 "$state"
  "$python" - "$pilots" "$state" "${MESSENGER_VOLATILE_CONFERENCE:-false}" <<'PY'
import json
from pathlib import Path
import sys

sys.path.insert(0, sys.argv[1])
from loopback import prepare

state = Path(sys.argv[2])
if sys.argv[3] not in ("true", "false"):
    raise SystemExit("MESSENGER_VOLATILE_CONFERENCE must be true or false")
prepare(state, volatile_membership=sys.argv[3] == "true")
if sys.argv[3] == "true":
    module = state / "conference.json"
    config = json.loads(module.read_text())
    config.update(max_rooms=1, private_invites=True)
    module.write_text(json.dumps(config))
p = state / "livekit.yaml"
config = json.loads(p.read_text())
# 10.0.2.2 in Android's emulator NAT reaches its host loopback, i.e. this
# isolated namespace. Keep real interfaces filtered and retain loopback ICE/TCP
# as a fallback through adb reverse. No external STUN, TURN or host IP discovery.
config["rtc"].update(node_ip="10.0.2.2", advertise_internal_ip=True)
p.write_text(json.dumps(config))
PY
  "$LIVEKIT_SERVER" --config "$state/livekit.yaml" >"$state/livekit.log" 2>&1 &
  conference_sfu_pid=$!
  start_synapse conference-synapse --conference-config "$state/conference.json"
  # The TLS key belongs solely to this runner. The debug APK contains only the
  # public issuing certificate. Never start Caddy's system service or admin API.
  cat >"$state/Caddyfile" <<EOF
{
  admin off
  auto_https disable_redirects
  skip_install_trust
}
https://localhost:8448 {
  bind 127.0.0.1
  tls "$tls/server.pem" "$tls/server.key"
  @token path /_matrix/client/v1/rtc/livekit/get_token /_matrix/client/unstable/io.element.msc4195/rtc/livekit/get_token
  @client path /_matrix/client/* /_matrix/media/* /_synapse/client/vellivex/*
  route {
    rewrite @token /_synapse/client/vellivex/conference/v1/token
    reverse_proxy @client 127.0.0.1:8008
    respond 404
  }
}
https://localhost:8449 {
  bind 127.0.0.1
  tls "$tls/server.pem" "$tls/server.key"
  @signal path /rtc /rtc/*
  route {
    reverse_proxy @signal 127.0.0.1:7880
    respond 404
  }
}
EOF
  XDG_DATA_HOME="$state/data" XDG_CONFIG_HOME="$state/config" "$CADDY_BIN" run --config "$state/Caddyfile" \
    --adapter caddyfile >"$state/caddy.log" 2>&1 &
  conference_proxy_pid=$!
  local checks=(curl --noproxy '*' --silent --show-error --cacert "$tls/issuer.pem" --max-time 4)
  "${checks[@]}" --fail --retry 12 --retry-connrefused --retry-delay 1 https://localhost:8448/_matrix/client/versions >/dev/null
  local outcome
  outcome=$("${checks[@]}" -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -d '{}' \
    https://localhost:8448/_matrix/client/v1/rtc/livekit/get_token)
  [[ $outcome == 401 ]]
  outcome=$("${checks[@]}" -o /dev/null -w '%{http_code}' https://localhost:8449/twirp/livekit.RoomService/ListRooms)
  [[ $outcome == 404 ]]
  kill -0 "$conference_sfu_pid" "$conference_proxy_pid"
  "${adb[@]}" reverse tcp:8448 tcp:8448
  "${adb[@]}" reverse tcp:8449 tcp:8449
  "${adb[@]}" reverse tcp:7881 tcp:7881
}

conference_diagnostics() {
  local log=$1 result=$2 state=$3
  "$python" - "$log" "$result" "$state" <<'PYTHON'
from pathlib import Path
import re
import sqlite3
import sys

log, verdict, state = sys.argv[1:]
progress = {"bootstrap_stage", "signin_stage", "peer_stage", "session_saved", "session_readable", "crypto_store",
            "identity_setup_failed", "native_versions_ok", "native_versions_timeout", "native_tls_rejected",
            "signed_in_devices", "verified_pairs", "joined_room_members",
            "service_discovered", "widget_join_gestures", "verified_widgets", "audio_directions",
            "video_directions", "hangups", "volatile_membership", "private_widgets",
            "private_noncontacts", "private_stage", "private_step", "private_pending",
            "private_joined", "private_host_count"}
progress.update("media_" + stage for stage in (
    "observed", "join_clicked", "token_requested", "token_denied", "admitted", "capture_audio", "capture_video",
    "peer_created", "connected", "key_requested", "received_key", "protected_tracks",
    "input_audio_energy", "sent_audio_packets", "received_audio_packets", "audio_meter_available",
    "received_audio_samples", "attached_audio", "playing_audio", "source_marker", "remote_marker",
    "audio_sender_enabled", "audio_receiver_enabled", "received_audio_concealment",
    "audio_samples_available", "audio_jitter_emitted", "audio_bytes_growing",
    "decoded_audio", "decoded_video", "playing_video"))
progress.update("private_" + stage for stage in tuple(progress) if stage.startswith("media_"))
sources = {"MessengerConferenceMediaTest", "MessengerConferenceWidgetProbe", "MessengerLocalSynapseTest",
           "MatrixRepository", "MessengerEmailAuth", "MessengerSessionStore", "MessengerConference",
           "MessengerConferenceWidget", "MessengerConferenceOlmFixture", "ConferenceDevicePeer",
           "MessengerConferenceSession", "MessengerConferenceProof", "MessengerPrivateConferenceKeys",
           "MessengerPrivateConference", "MessengerCallProtocol", "MessengerPrivateRoster"}
exceptions = {"AssertionError", "IllegalArgumentException", "IllegalStateException", "ClassNotFoundException",
              "NoClassDefFoundError", "SecurityException", "SSLHandshakeException", "SSLPeerUnverifiedException",
              "ConnectException", "SocketTimeoutException", "TimeoutCancellationException", "UnknownHostException",
              "NetworkOnMainThreadException", "UnsatisfiedLinkError", "OutOfMemoryError"}
facts = set()
with open(log, errors="replace") as records:
    for line in records:
        line = line.rstrip("\r\n")
        marker = re.fullmatch(r"INSTRUMENTATION_STATUS: conference_([a-z_]+)=([0-9]{1,3})", line)
        if marker and marker[1] in progress:
            print(f"INSTRUMENTATION_STATUS: conference_{marker[1]}={int(marker[2])}")
        if verdict != "FAIL":
            continue
        if line == "INSTRUMENTATION_STATUS: class=com.vellivex.messenger.MessengerConferenceMediaTest":
            facts.add("conference_junit_class_seen=1")
        if line == "INSTRUMENTATION_STATUS: test=twoVerifiedMembersExchangeEncryptedMediaAndReleaseTheirCapture":
            facts.add("conference_junit_method_seen=1")
        status = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (-?[0-9])", line)
        if status:
            facts.add(f"conference_junit_status={int(status[1])}")
        error = re.match(r"^(?:INSTRUMENTATION_STATUS: stack=|Caused by: |)(?:[A-Za-z_][A-Za-z0-9_$]*\.)*"
                         r"([A-Za-z_][A-Za-z0-9_$]*)(?:$|:)", line)
        if error and error[1] in exceptions:
            facts.add(f"conference_failure_kind={error[1]}")
        frame = re.fullmatch(r"\s*at com\.vellivex\.messenger\.[A-Za-z0-9_.$<>-]+\(([A-Za-z]+)\.kt:([1-9][0-9]{0,4})\)", line)
        if frame and frame[1] in sources:
            facts.add(f"conference_source_line={frame[1]}.kt:{int(frame[2])}")
if verdict == "FAIL":
    # Counts distinguish transport failure from incomplete SDK sign-in. No row
    # contents, usernames, codes or request details are read from either database.
    for db, table, name in [("email.sqlite", "challenges", "otp_requests"),
                            ("homeserver.sqlite", "devices", "devices"),
                            ("homeserver.sqlite", "access_tokens", "sessions"),
                            ("homeserver.sqlite", "e2e_device_keys_json", "device_keys"),
                            ("homeserver.sqlite", "e2e_cross_signing_keys", "identity_keys")]:
        database = Path(state, db)
        try:
            connection = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)
            try:
                count, = connection.execute("SELECT count(*) FROM " + table).fetchone()
                facts.add(f"conference_fixture_{name}={count}")
            finally:
                connection.close()
        except sqlite3.Error:
            pass
    print("\n".join(sorted(facts)))
PYTHON
}

conference_speech_input() {
  # The debug WebView's capture implementation reads this tagged speech clip.
  local serial=$1 low=$2 high=$3 build_type app_dir clip=cache/conference-speech.wav
  local speech="$work_dir/conference-$serial.wav"
  local device=("${adb[0]}" -s "$serial")
  build_type=$("${device[@]}" shell getprop ro.build.type | tr -d '\r')
  [[ $build_type == userdebug || $build_type == eng ]]
  ffmpeg -nostdin -loglevel error -f lavfi -i "sine=frequency=$low:duration=0.8:sample_rate=48000" \
    -f lavfi -i "sine=frequency=$high:duration=0.8:sample_rate=48000" \
    -f lavfi -i 'flite=text=Voice check. One two three four five.:voice=slt' \
    -filter_complex '[0:a][1:a]amix=inputs=2:normalize=0[tag];[2:a]aresample=48000[voice];[tag][voice]concat=n=2:v=0:a=1' \
    -ac 1 -ar 48000 -c:a pcm_s16le "$speech"
  app_dir=$("${device[@]}" shell run-as "$test_app" pwd | tr -d '\r')
  [[ $app_dir == "/data/user/0/$test_app" || $app_dir == "/data/data/$test_app" ]]
  "${device[@]}" shell run-as "$test_app" mkdir -p cache
  "${device[@]}" shell -T "run-as $test_app sh -c 'cat > $clip'" <"$speech"
  "${device[@]}" exec-out run-as "$test_app" cat "$clip" | cmp -s - "$speech"
  printf 'webview-command-line --use-fake-device-for-media-stream --use-file-for-fake-audio-capture=%s/%s\n' "$app_dir" "$clip" |
    "${device[@]}" shell -T 'cat > /data/local/tmp/webview-command-line && chmod 644 /data/local/tmp/webview-command-line'
  "${device[@]}" shell am force-stop "$test_app"
}

start_conference_peer() {
  local peer=("${adb[0]}" -s emulator-5556) port booted='' deadline=$((SECONDS + 300))
  printf 'no\n' | "$sdk_tools/avdmanager" create avd --name vellivex-conference-peer --package "$system_image"
  local config="$ANDROID_AVD_HOME/vellivex-conference-peer.avd/config.ini"
  sed -i -e '/^hw.audioInput=/d' -e '/^hw.audioOutput=/d' "$config"
  printf '%s\n' 'hw.audioInput=yes' 'hw.audioOutput=yes' >>"$config"
  "$emulator" -avd vellivex-conference-peer -port 5556 -accel on -gpu swiftshader -cores 2 -memory 2048 \
    -camera-front emulated -camera-back emulated -no-window -allow-host-audio -no-snapshot -no-boot-anim \
    >"$work_dir/peer-emulator.log" 2>&1 &
  peer_emulator_pid=$!
  while (( SECONDS < deadline )) && kill -0 "$peer_emulator_pid" 2>/dev/null; do
    booted=$(timeout 5 "${peer[@]}" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
    [[ $booted == 1 ]] && break
    sleep 2
  done
  [[ $booted == 1 ]]
  "${peer[@]}" shell wm dismiss-keyguard
  "${peer[@]}" shell wm size 720x1280
  "${peer[@]}" shell wm density 320
  "${peer[@]}" install -t "$app_apk" >/dev/null
  "${peer[@]}" install -t "$test_apk" >/dev/null
  # Each emulator reaches the same private coordinator and media service through its own ADB transport.
  for port in 8008 8025 8030 8448 8449 7881; do "${peer[@]}" reverse "tcp:$port" "tcp:$port"; done
  "${adb[@]}" reverse tcp:8030 tcp:8030
  openssl rand -hex 32 >"$work_dir/conference-peer-key"
  chmod 600 "$work_dir/conference-peer-key"
  "$python" "$messenger_dir/scripts/app-to-app-coordinator.py" --key-file "$work_dir/conference-peer-key" \
    --mailbox-key-file "$work_dir/conference-synapse/mailbox-key" --report "$work_dir/conference-peer-state.json" \
    >"$work_dir/conference-peer.log" 2>&1 &
  conference_peer_coordinator_pid=$!
  for _ in {1..50}; do
    if [[ -s $work_dir/conference-peer-state.json ]]; then break; fi
    sleep 0.1
  done
  [[ -s $work_dir/conference-peer-state.json ]]
  kill -0 "$conference_peer_coordinator_pid"
}

conference_instrument() {
  local serial=$1 log=$2
  shift 2
  timeout 14m "${adb[0]}" -s "$serial" shell am instrument -w -r \
    -e class com.vellivex.messenger.MessengerConferenceMediaTest \
    -e disableAnalytics true -e messengerMailboxKey "$mailbox_key" \
    -e messengerVolatileMembership "${MESSENGER_VOLATILE_CONFERENCE:-false}" \
    -e messengerConferenceHomeserver https://localhost:8448 -e messengerConferenceSfu wss://localhost:8449 \
    -e messengerConferenceCa "$(base64 -w0 "$conference_prepared/conference-tls/issuer.der")" "$@" "$runner" 2>&1 \
    | tr -d '\r' >"$log"
}

conference_check_result() {
  local log=$1 expected=$2 marker
  grep -Fqx 'INSTRUMENTATION_STATUS_CODE: 0' "$log" &&
    grep -Fqx 'INSTRUMENTATION_CODE: -1' "$log" &&
    grep -Eq '^OK \([1-9][0-9]* tests?\)$' "$log" &&
    ! grep -Eq '^INSTRUMENTATION_STATUS_CODE: -[0-9]+$' "$log" || return 1
  for marker in verified_widgets audio_directions video_directions hangups; do
    grep -Fqx "INSTRUMENTATION_STATUS: conference_$marker=$expected" "$log" || return 1
  done
  if [[ ${MESSENGER_VOLATILE_CONFERENCE:-false} == true ]]; then
    grep -Fqx "INSTRUMENTATION_STATUS: conference_volatile_membership=$expected" "$log" || return 1
    grep -Fqx "INSTRUMENTATION_STATUS: conference_private_widgets=$expected" "$log" || return 1
  fi
  if [[ $expected == 1 ]]; then
    if [[ ${MESSENGER_VOLATILE_CONFERENCE:-false} == true ]]; then
      grep -Fqx "INSTRUMENTATION_STATUS: conference_private_noncontacts=1" "$log" || return 1
    fi
    for marker in source_marker remote_marker playing_audio received_audio_samples decoded_audio decoded_video; do
      grep -Fqx "INSTRUMENTATION_STATUS: conference_media_$marker=1" "$log" || return 1
      if [[ ${MESSENGER_VOLATILE_CONFERENCE:-false} == true ]]; then
        grep -Fqx "INSTRUMENTATION_STATUS: conference_private_media_$marker=1" "$log" || return 1
      fi
    done
  fi
}

run_conference_device() {
  start_conference
  run_instrumentation 'MessengerProductionHttpsTest#nativeClientRejectsAnUntrustedLoopbackCertificate'
  local count=${MESSENGER_CONFERENCE_DEVICE_COUNT:-2} first="$work_dir/conference-first.txt" second="$work_dir/conference-second.txt"
  local verdict=PASS report="$evidence_dir/conference-device.log" key first_pid second_pid marker
  [[ $count == 1 || $count == 2 ]]
  conference_speech_input emulator-5554 941 1477
  if [[ $count == 2 ]]; then
    start_conference_peer
    conference_speech_input emulator-5556 697 1209
    key=$(<"$work_dir/conference-peer-key")
    conference_instrument emulator-5554 "$first" -e messengerConferenceRole A -e messengerCoordinatorKey "$key" &
    first_pid=$!
    conference_instrument emulator-5556 "$second" -e messengerConferenceRole B -e messengerCoordinatorKey "$key" &
    second_pid=$!
    wait "$first_pid" || verdict=FAIL
    wait "$second_pid" || verdict=FAIL
    conference_check_result "$first" 1 || verdict=FAIL
    conference_check_result "$second" 1 || verdict=FAIL
  else
    conference_instrument emulator-5554 "$first" || verdict=FAIL
    conference_check_result "$first" 2 || verdict=FAIL
  fi
  local storage=""
  if [[ ${MESSENGER_VOLATILE_CONFERENCE:-false} == true ]]; then
    if PYTHONPATH="$messenger_dir/server" "$python" -B "$messenger_dir/pilots/conference/check_volatile.py" \
        "$work_dir/conference-synapse/homeserver.sqlite"; then
      storage=PASS
    else
      storage=FAIL
      verdict=FAIL
    fi
  fi
  {
    if [[ -n $storage ]]; then echo "$storage volatile conference storage check"; fi
    if [[ $count == 2 ]]; then echo 'First Android installation'; fi
    conference_diagnostics "$first" "$verdict" "$work_dir/conference-synapse"
    if [[ $count == 2 ]]; then
      echo 'Second Android installation'
      conference_diagnostics "$second" "$verdict" "$work_dir/conference-synapse"
      if [[ $verdict == PASS ]]; then
        for marker in verified_widgets audio_directions video_directions hangups; do
          printf 'INSTRUMENTATION_STATUS: conference_%s=2\n' "$marker"
        done
        if [[ $storage == PASS ]]; then
          echo 'INSTRUMENTATION_STATUS: conference_volatile_membership=2'
          echo 'INSTRUMENTATION_STATUS: conference_private_noncontacts=2'
          echo 'INSTRUMENTATION_STATUS: conference_private_widgets=2'
        fi
      fi
    fi
    echo "$verdict Android conference instrumentation on isolated TLS, Synapse and SFU"
  } | tee "$report"
  [[ $verdict == PASS ]]
}
