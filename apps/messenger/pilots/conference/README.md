# Local MatrixRTC conference

This opt-in fixture adds encrypted-room admission to a dedicated LiveKit SFU. The existing three-person peer-to-peer call protocol keeps its previous contract. The conference handles up to 20 concurrent ordinary media participants in an invite-only encrypted group with two to 100 joined accounts. A member's phone must explicitly request admission. SFU admission alone establishes transport security. Sender keys and media-frame encryption require a compatible Messenger client.

## Run the gated integration

Use Python 3.12 with `apps/messenger/server/requirements.txt` and the adjacent `requirements.txt` installed. Use the official LiveKit 1.13.11 server on an ordinary Linux host with loopback networking. The amd64 release archive `livekit_1.13.11_linux_amd64.tar.gz` has SHA-256 `1e9ee90ca301e1842b2887fc77cb122759756a9c8aeb4334ee91de3325ec43fb`. Extract its `livekit-server` into a private directory after verification.

From the repository root:

```sh
LIVEKIT_SERVER=/absolute/path/to/livekit-server \
  PYTHONPATH=apps/messenger/server:apps/messenger/server/tests \
  python apps/messenger/pilots/conference/test_admission.py ConferenceMatrixIntegration -v
```

This test starts isolated Synapse and LiveKit instances, signs in disposable Matrix accounts, joins 100 ordinary accounts to an encrypted group, registers actual Matrix device and cross-signing keys for a subset, and checks admission, private-room restrictions, power migration, token grants and removal after membership loss. A separate check opens an authenticated LiveKit signaling connection and reads the actual ICE server URLs supplied to a caller. It requires exactly `stun:localhost:3478`.

### Exercise 20 encrypted media clients

Prepare Python 3.12 with `apps/messenger/server/requirements.txt` and `apps/messenger/pilots/conference/requirements-media.txt`. Provide the verified LiveKit executable above and coturn’s `turnserver` on PATH. Leave the system coturn service disabled. The native media client needs an interface it can use for ICE. In a dedicated, fresh Linux network namespace with no external links, enable loopback and an unconnected dummy. The address comes from the IPv4 documentation range. Do not add a default route.

```sh
ip link set lo up
ip link add vxrtc0 type dummy
ip address add 192.0.2.1/32 dev vxrtc0
ip link set vxrtc0 up
```

In that namespace, as an unprivileged user, run the following from the repository root.

```sh
LIVEKIT_SERVER=/absolute/path/to/livekit-server OPENBLAS_NUM_THREADS=1 \
  PYTHONPATH=apps/messenger/server timeout 165s \
  python apps/messenger/pilots/conference/test_media.py
```

The check verifies isolation, starts a local STUN responder with TURN disabled and uses a disposable SFU. Signalling and control stay on loopback. The SFU advertises the dummy address for media only. This configuration is exclusive to the isolated media test. Twenty synthetic callers publish distinct tones and moving video patterns with per-sender keys. Every caller subscribes to the other 19 microphones and two neighbouring cameras. The test requires GCM on every selected track, verifies 40 moving video paths and checks the expected tone on all 380 audio paths in batches while subscriptions stay active. It also checks that the original 20 connections survive a refused extra join, then retries the same ticket after one caller leaves.

All test identities, grants and media sources are disposable. Each participant has an independent native media engine. The test coordinator supplies synthetic sender keys to each process through a private pipe. Run the separate Matrix admission and Android device checks for authenticated key distribution and handset interoperability. The small video frames and isolated network cannot establish public capacity, data allowances or real-world call quality.

## Volatile conference membership

For a fresh Android fixture, set `MESSENGER_VOLATILE_CONFERENCE=true` when running the `conference-capacity` suite. For manual setup add `--volatile-membership` to the `loopback.py` command below. This sets `volatile_membership: true` on the conference module and advertises `matrixrtc-volatile-v1`. The standard Android client requires this protocol. Leaving the flag off exercises the legacy debug fixture.

The widget derives its participant list from the authenticated active-device lease. The server keeps conference grants in process memory. A departed participant disappears from the next confirmed roster. An unused grant expires after the 30-second ticket lifetime and a 60-second provider grace period, checked during roster reads and periodic sweeps. This mode refuses power migration and recognized conference room writes, including initial state, delayed events, sticky membership and call notices. Existing Matrix records are unaffected. Ordinary encrypted chat, pending to-device delivery and infrastructure logs remain outside this check.

The Android test requires a clean read-only scan of the disposable Synapse database by `check_volatile.py`. To test the write restrictions separately without an SFU, install the admission test dependencies above and run from the repository root.

```sh
PYTHONPATH=apps/messenger/server:apps/messenger/server/tests \
  python apps/messenger/pilots/conference/test_admission.py \
  ConferenceMatrixIntegration.test_volatile_membership_rejects_room_records_before_storage -v
```

## Local application wiring

1. Run `python apps/messenger/pilots/conference/loopback.py /tmp/vellivex-conference-unique` using a fresh private directory. The generated SFU config binds signaling and media to loopback, uses UDP for media, disables TURN and automatic room creation, sets the 20-participant limit and creates disposable API credentials.
2. Run `livekit-server --config /tmp/vellivex-conference-unique/livekit.yaml`. From a second shell start the local homeserver using `python apps/messenger/server/dev_server.py --state-dir /tmp/vellivex-hs-unique --port 8008 --mailbox-port 8025 --conference-config /tmp/vellivex-conference-unique/conference.json`.
3. For TLS frontend integration run Caddy with `--config apps/messenger/pilots/conference/Caddyfile.loopback.txt --adapter caddyfile`. A disposable test device must trust this local test CA. The SFU exposes signaling on its TLS origin, and the native client uses the usual homeserver origin for the authenticated MatrixRTC token request. No legacy OpenID token service is enabled.

Clients on the same machine can use the SFU's host candidate. The fixture explicitly advertises a loopback STUN address to clients. LiveKit 1.13.11 substitutes public Google STUN servers if `rtc.stun_servers` is missing or empty, even with TURN disabled and an explicit SFU node IP. For a local test requiring a STUN responder, run the packaged coturn executable inside the disposable network namespace with `turnserver -n --stun-only --listening-ip=127.0.0.1 --listening-port=3478 --no-tcp --no-tls --no-dtls --no-cli`. Each Android emulator has its own loopback interface.

A production conference requires a separate network configuration. Use only an approved Vellivex-operated discovery endpoint that callers can reach, verify its exact address in the SFU's authenticated join response, and test media from real external devices. The loopback fixture and its test do not authorize public relay access.

The `conference` field is absent from v1 group call capabilities on existing installations. When configured, it contains `protocol` (legacy `matrixrtc` or `matrixrtc-volatile-v1`), `maxParticipants: 20`, `serviceUrl` (the HTTPS homeserver origin) and `sfuUrl` (the WSS SFU origin). Synapse's authenticated `/rtc/transports` returns one URL-only `livekit` transport. The loopback proxy forwards both stable and unstable Matrix client `rtc/livekit/get_token` paths to the native, bearer-authenticated conference resource. It never proxies the media server's control API.

The server accepts only the local room-wide call slot. It checks the authenticated native Matrix device, valid token, live Megolm/invite-only group, current join event, and the account's current master → self-signing → device Ed25519 chain. A grant is for a single opaque SFU room and MatrixRTC member. It permits microphone/camera publication and subscription. The SFU counts joined connections atomically; outstanding credentials or the number of people in the chat do not reserve all seats. No credentials grant room management or recording.

The authenticated `/_synapse/client/vellivex/conference/v1/devices` POST accepts `{"room":"…"}`. An admitted, connected device receives a room epoch and rows of `[Matrix user, Matrix device, active SFU participant SID, MatrixRTC member ID]`. A client must check recipients' trusted Matrix identities and the current connection before releasing a frame key. The roster never contains nonparticipants. Clients must fail closed on refused or stale leases. A device joining the SFU can receive an empty roster briefly until its connection becomes active.

In the legacy fixture only, an existing group's creator can enable call membership writes with an authenticated POST to `/_synapse/client/vellivex/conference/v1/enable` containing `room` and `expectedPowerEvent`. The module compares the current power-event revision, retains all unrelated permissions and updates only `org.matrix.msc3401.call.member`. A change in revision returns 409. A short room-local write barrier drains already admitted edits; competing power changes may retry. This requires the pinned, single-writer nonfederated Synapse installation. The call membership event must carry the sender's own device, state key and approved transport. An empty leave event can clear only that same device's state.

An ordinary caller leaving returns their media seat. Loss of room entitlement, trusted device keys or an active grant's Matrix session retires that SFU room. The old SFU alias is never reused. Membership is rechecked at admission, on key roster requests and during a four-second sweep. A dedicated SFU with auto-create disabled is required so a stale ticket cannot reopen a retired room. When Synapse restarts it removes any old Vellivex conference sessions before admitting new calls. Server logs and remote media address exposure need a separate review before operating outside loopback.

## Limit a shared-host trial

Set `max_rooms` to `1` inside the relay module’s `conference` configuration to allow one conference at a time. This optional setting accepts integers from 1 to 6 and defaults to 6 for existing configurations. It leaves the 20-person limit per conference and the independent three-person calling service unchanged. A room awaiting confirmed removal continues to occupy capacity.

If the periodic room inventory fails, the admission service discards the in-memory rosters and suspends new tickets and leases until it can remove the previous conference rooms. Callers then need fresh admission. An unknown participant, duplicated seat, excessive seat count or unreadable roster retires that room. During a control outage the service cannot guarantee immediate termination of existing media traffic. Use an independent network traffic limit.

### Estimate transfer before a trial

From the repository root, run the offline calculator with explicit assumptions. This example models 20 audio senders, 20 video senders and one selected remote camera per listener over ten minutes.

```sh
python3 apps/messenger/server/deploy/conference_capacity.py \
  --people 20 --seconds 600 --audio-kbps 40 --video-kbps 400 \
  --remote-videos 1 --overhead-percent 25
```

At these illustrative bitrates the server would send 2.175 GB. Set both video values to zero for a 1.425 GB audio-only estimate, or use 19 remote videos for a 15.675 GB estimate. The calculation uses decimal GB and assumes every listener receives all other audio streams throughout the call. Actual codec rate, simulcast layers, retransmission, relay paths, signalling and participant activity can change the result.

Use `--remaining-bytes` and `--reserve-bytes` together to compare the estimate with a verified shared outbound allowance after reserving other traffic. Without both figures the comparison stays unknown. The calculator never opens ports or authorises spending. Before enabling free-only use, verify account terms and the current billing period, check CPU credits and memory under load, and enforce an independent non-renewing cap on **all** conference egress. The TURN namespace budget covers only traffic crossing that namespace. One busy conference can still exceed a transfer allowance.

Run the admission, recovery and calculation checks without a network connection using the pinned homeserver environment.

```sh
cd apps/messenger/server
PYTHONPATH=.:tests python3 -m unittest test_group_calls_conference -v
```

## Stockholm trial staging

This prepares a private candidate for one 20-person room on the existing host. Staging has no effect on the running stack. Keep the existing TURN allocation separate. The conference allowance is at most 1 GiB combined and ends before 23:59 UTC on 31 December 2026. An uninterrupted busy room at the illustrative rates above reaches that ceiling after about 429 seconds of audio or 214 seconds with one remote camera per listener. Real signalling, retransmissions, video layers and other overhead shorten the available time.

From `apps/messenger/server/deploy`, use the pinned server Python environment. Use an owner-only snapshot containing the installed tunnel `Caddyfile` and JSON-formatted `homeserver.yaml`, both mode 0600. Choose a fresh destination under an owner-only directory. Supply the previously approved instance address and actual non-root Synapse UID.

```sh
python3 stage_conference.py "$snapshot" "$candidate" --public "$approved_ipv4" --synapse-uid "$synapse_uid"
python3 check_conference_stage.py "$candidate" "$livekit_binary" "$caddy_binary"
```

The second command checks the Linux amd64 LiveKit 1.13.11 binary digest, parses its port list, runs Caddy 2.11.9 validation and checks Python dependencies. Use trusted local executables. Neither command starts a listener. The output omits secrets and contains only the necessary Synapse changes. Never replace the entire homeserver file with that fragment.

Run the following checks from the repository root. The privileged test is for a disposable Linux CI machine with iproute2, nftables and systemd-socket-proxyd. It connects two new namespaces only to each other and removes them on exit.

```sh
PYTHONPATH=apps/messenger/server:apps/messenger/server/tests python3 -m unittest test_conference_stage test_group_calls_conference -v
PYTHONPATH=apps/messenger/server:apps/messenger/server/tests python3 apps/messenger/pilots/conference/test_admission.py ConferenceMatrixIntegration -v
sudo python3 -B apps/messenger/server/tests/test_conference_netns.py
```

### Rehearsal and release gates

1. Rehearse backup, restoration, service isolation, grant exhaustion and removal on disposable infrastructure. Check target systemd support for network namespaces, credentials, socket proxying and resource limits. Verify the pinned Synapse image includes the updated conference module and API. Measure memory, CPU credits and traffic alongside normal workloads. The SFU limit is one CPU and 512 MiB with 32 MiB per bridge. These limits alone cannot establish capacity.
2. Verify the tunnel supports WebSockets, that edge and application logs exclude tokens, query strings and room metadata, and that ingress allows only the reviewed routes. The public signalling origin is the existing Messenger WSS origin. The client appends the RTC path. Do not expose the control API, TCP 7880, a second DNS origin or any additional relay range.
3. Rehearse `conference_network.py up --uplink "$interface" --private "$host_private_ipv4" --public "$approved_ipv4"` as administrator only on the intended host during an authorized window. It creates a closed namespace with a dedicated veth, destination NAT and two scoped Docker forwarding rules. It requires existing IPv4 forwarding and DOCKER-USER. No cloud ingress is changed. Verify the private host address, matching public association, spare UDP 7882 and subnet 10.203.0.0/30 first.
4. The generated units expect the validated binary at `/usr/local/lib/vellivex-sfu/livekit-server`. Supply root-only `/etc/vellivex-sfu/livekit.yaml` and a keyed LiveKit mapping in `/etc/vellivex-sfu/conference-livekit-keys`. Provision a dedicated API key and strong secret locally. Mount those two values separately into Synapse at the paths in the candidate. Mount only `/run/vellivex-sfu/control` in Synapse and only `/run/vellivex-sfu/signal` in the root Caddy container, each read-only at `/run/vellivex-sfu`. Inspect resulting ownership and ensure neither container sees the other socket. Verify all five units, start the SFU and two sockets manually and leave automatic restart disabled.
5. A single operator action `conference_gate.py grant --bytes "$reserved_bytes"` irreversibly reserves a positive amount up to 1073741824 bytes. The grant meters UDP in both directions and local signalling and control TCP in both directions. External TLS framing, Matrix API calls and traffic dropped before reaching the namespace are outside that counter. Leave headroom and verify an independent external allowance monitor and automatic withdrawal before opening. The kernel stops forwarding at exhaustion or shortly before expiry. A reboot, interrupted installation or early close forfeits unused bytes. Preserve the journal across rollback and recovery.
6. Only after these checks, apply the reviewed changes to a copy of the installed configuration and verify the existing settings survive. Recreate the affected containers with their mounts. Restrict any authorized new ingress to UDP 7882. Verify anonymous denial, the exact authenticated transport, the advertised public IPv4 media candidate, private socket isolation and encrypted two-device media from different networks. The Android hostname policy may filter the separate EC2 STUN hostname. Check the resulting ICE path without relaxing that policy. Stop on any failure. Retain the existing admission, twenty-device encryption and over-capacity checks before promising twenty-person availability.

### Withdrawal

Close the gate first with `conference_gate.py close`. Withdraw the trial UDP rule and restore the exact saved Caddy and Synapse configuration and mounts. Recreate affected containers, stop both sockets, their proxy services and the SFU, then run `conference_network.py down`. Remove trial units and credentials, preserve the consumed-grant journal and verify anonymous and authenticated trial routes are withdrawn, normal chat and calls work and the separate TURN configuration is unchanged. Arrange withdrawal on exhaustion and before the deadline even if no one joins. The traffic gate does not remove discovery, cloud rules or files.
