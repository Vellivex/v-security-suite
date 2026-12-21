# SPDX-License-Identifier: GPL-3.0-or-later
"""Bounded SFU smoke test in a disposable Linux network namespace, with no physical devices."""
import asyncio
from collections import Counter
from contextlib import AsyncExitStack, aclosing, contextmanager
import json
import logging
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile

import aiohttp
from livekit import rtc
import numpy as np

from loopback import prepare


PARTICIPANTS = 20
RATE = 48000
SAMPLES = RATE // 50
WIDTH, HEIGHT = 160, 96
MIC, CAMERA = rtc.TrackSource.SOURCE_MICROPHONE, rtc.TrackSource.SOURCE_CAMERA
SEATS = range(20)
MEDIA_INTERFACE = "vxrtc0"
MEDIA_IP = "192.0.2.1"


def require(condition):
    if not condition:
        raise AssertionError("Conference media check failed")


def verify_isolation():
    # Native WebRTC ignores IFF_LOOPBACK adapters. Only an unconnected Linux
    # dummy is permitted alongside lo, with no uplink, forwarding peer or gateway.
    def inspect(*args):
        output = subprocess.check_output(["ip", "-j", *args], stderr=subprocess.DEVNULL, timeout=5)
        return json.loads(output)

    links = {link["ifname"]: link for link in inspect("-d", "link", "show")}
    require(set(links) == {"lo", MEDIA_INTERFACE})
    require("LOOPBACK" in links["lo"]["flags"] and all("UP" in link["flags"] for link in links.values()))
    require(links[MEDIA_INTERFACE].get("linkinfo", {}).get("info_kind") == "dummy")
    addresses = inspect("-4", "address", "show", "dev", MEDIA_INTERFACE)
    require([(addr["local"], addr["prefixlen"]) for link in addresses for addr in link["addr_info"]]
            == [(MEDIA_IP, 32)])
    for family in ("-4", "-6"):
        for route in inspect(family, "route", "show", "table", "all"):
            if route.get("type") in {"unreachable", "prohibit", "blackhole", "throw"}:
                continue
            require(route.get("dev") in links and route.get("dst") not in (None, "default", "0.0.0.0/0", "::/0"))
            require(not ({"gateway", "via", "nexthops", "nhid"} & route.keys()))


def port(kind):
    with socket.socket(socket.AF_INET, kind) as sock:
        sock.bind((MEDIA_IP if kind == socket.SOCK_DGRAM else "127.0.0.1", 0))
        return sock.getsockname()[1]


def neighbours(seat):
    # Every microphone goes to the entire room. Each camera has two different receivers.
    return ((seat - 1) % PARTICIPANTS, (seat + 1) % PARTICIPANTS)


def tone(seat):
    cycles = 7 + 3 * seat
    samples = (9000 * np.sin(2 * np.pi * cycles * np.arange(SAMPLES) / SAMPLES)).astype(np.int16)
    return rtc.AudioFrame(samples.tobytes(), RATE, 1, SAMPLES)


def tone_matches(frame, seat):
    samples = np.frombuffer(frame.data, dtype=np.int16)
    if samples.size == 0 or np.abs(samples.astype(float)).max() < 100:
        return False
    peak = np.argmax(np.abs(np.fft.rfft(samples)))
    return abs(peak * frame.sample_rate / samples.size - (7 + 3 * seat) * 50) <= 50


def picture(seat, phase):
    # Five high-contrast bands identify the source. The moving lower half rules out a still image.
    y = np.empty((HEIGHT, WIDTH), dtype=np.uint8)
    for i, stripe in enumerate(np.hsplit(y, 5)):
        stripe[:] = 210 if (seat + 1) & (1 << i) else 40
    y[HEIGHT // 2:] = 210 if phase else 40
    data = y.tobytes() + bytes([128]) * (WIDTH * HEIGHT // 2)
    return rtc.VideoFrame(WIDTH, HEIGHT, rtc.VideoBufferType.I420, data)


def picture_phase(frame, seat):
    y = np.frombuffer(frame.data, np.uint8, count=frame.width * frame.height).reshape(frame.height, frame.width)
    bands = [y[frame.height // 4, frame.width * (2 * i + 1) // 10] for i in range(5)]
    if any(abs(int(v) - 125) < 45 for v in bands):
        return None
    source = sum(1 << i for i, v in enumerate(bands) if v > 125)
    marker = int(y[frame.height * 3 // 4, frame.width // 2])
    if source == seat + 1 and abs(marker - 125) >= 45:
        return marker > 125
    return None


async def capture(seat, audio, video, stopped):
    # Batch five 20 ms blocks per callback, which wakes every Room listener.
    # The encoder still consumes the same number of samples in real time.
    sound = rtc.AudioFrame(tone(seat).data.tobytes() * 5, RATE, 1, SAMPLES * 5)
    images = (picture(seat, False), picture(seat, True))
    counter = 0
    await asyncio.sleep(seat * .005)
    while not stopped.is_set():
        if counter % 2 == 0:
            video.capture_frame(images[(counter // 2) % 2])
        await audio.capture_frame(sound)
        counter += 1


async def check_audio(track, seat):
    async with aclosing(rtc.AudioStream(track, capacity=4, sample_rate=RATE, num_channels=1, frame_size_ms=20)) as stream:
        matches = 0
        async for event in stream:
            matches = matches + 1 if tone_matches(event.frame, seat) else 0
            if matches >= 4:
                return
    raise AssertionError("Remote audio ended early")


async def check_video(track, seat):
    async with aclosing(rtc.VideoStream(track, capacity=4, format=rtc.VideoBufferType.I420)) as stream:
        phases = set()
        async for event in stream:
            phase = picture_phase(event.frame, seat)
            if phase is not None:
                phases.add(phase)
            if len(phases) == 2:
                return
    raise AssertionError("Remote video ended early")


async def subscribe(client, ids, seat):
    tracks = {}
    expected = {(j, MIC) for j in SEATS if j != seat} | {(j, CAMERA) for j in neighbours(seat)}
    while len(tracks) < len(expected):
        for j, kind in expected - tracks.keys():
            participant = client.remote_participants.get(ids[j])
            if participant is None:
                continue
            for pub in participant.track_publications.values():
                if pub.source == kind:
                    require(pub.encryption_type == rtc.EncryptionType.GCM)
                    tracks[j, kind] = pub
        await asyncio.sleep(.05)
    for pub in tracks.values():
        pub.set_subscribed(True)
    while any(pub.track is None for pub in tracks.values()):
        await asyncio.sleep(.05)
    return tracks


# Never publish raw SDK logs, media, credentials, network addresses or participant identifiers.
async def diagnose_video(tasks, state_counts):
    await asyncio.sleep(10)
    stalled = [(task, pub) for task, pub in tasks if not task.done()]
    if not stalled:
        return
    # The public SDK maps InboundRtp.inbound into InboundRtpStreamStats.
    async def counters(pub):
        if not pub.track:
            return (0, 0, 0, 0, 0)
        try:
            async with asyncio.timeout(3):
                stats = [s.inbound_rtp.inbound for s in await pub.track.get_stats()
                         if s.HasField("inbound_rtp") and s.inbound_rtp.stream.kind == "video"]
            return (1, int(bool(stats)), int(any(s.bytes_received for s in stats)),
                    int(any(s.frames_received for s in stats)), int(any(s.frames_decoded for s in stats)))
        except Exception:
            return (1, 0, 0, 0, 0)
    flags = await asyncio.gather(*(counters(pub) for _, pub in stalled))
    print("Video waiting:", len(stalled), "tracks/stats/bytes/received/decoded:", *(sum(v) for v in zip(*flags)),
          "encryption status counts:", *[state_counts.get(i, 0) for i in range(7)], flush=True)


async def publish(client, audio, video):
    microphone = rtc.LocalAudioTrack.create_audio_track("tone", audio)
    camera = rtc.LocalVideoTrack.create_video_track("pattern", video)
    publisher = client.local_participant
    sound = rtc.TrackPublishOptions(source=MIC, dtx=False, red=False)
    sound.audio_encoding.max_bitrate = 18000
    await publisher.publish_track(microphone, sound)
    await publisher.publish_track(camera, rtc.TrackPublishOptions(
        source=CAMERA, simulcast=False, video_codec=rtc.VideoCodec.VP8,
        video_encoding=rtc.VideoEncoding(max_bitrate=90000, max_framerate=6)))


async def wait_roster(media, room, members):
    async with asyncio.timeout(12):
        while True:
            active = await asyncio.to_thread(media.request, "roster", name=room)
            if set(active) == set(members):
                return active
            await asyncio.sleep(.2)


async def connect(client, url, ticket):
    # Use independent publisher and subscriber transports like the web widget.
    options = rtc.RoomOptions(auto_subscribe=False, encryption=rtc.E2EEOptions(),
        single_peer_connection=False, connect_timeout=8,
        rtc_config=rtc.RtcConfiguration(ice_servers=[rtc.IceServer(urls=["stun:127.0.0.1:3478"])]))
    await client.connect(url, ticket, options)
    require(client.e2ee_manager.enabled)


async def peer():
    # Only the parent has access to the API object. No credentials in argv or logs.
    verify_isolation()
    print("ready", flush=True)
    args = json.loads(await asyncio.to_thread(sys.stdin.readline))
    seat, ids, url = args["seat"], args["ids"], args["url"]
    require(seat in SEATS and len(ids) == len(SEATS) and len(set(ids)) == len(SEATS))
    require(url.startswith("ws://127.0.0.1:") and url.removeprefix("ws://127.0.0.1:").isdigit())
    client = rtc.Room()
    states = Counter()

    def count_state(_participant, state):
        states[int(state)] += 1

    async def expect(value):
        require((await asyncio.to_thread(sys.stdin.readline)).strip() == value)

    client.on("e2ee_state_changed", count_state)
    async with AsyncExitStack() as stack:
        stack.push_async_callback(client.disconnect)
        await connect(client, url, args["ticket"])
        require(client.local_participant.identity == ids[seat])
        print("joined", flush=True)
        await expect("publish")
        # Feed each worker the same disposable key map over private pipes.
        for j in SEATS:
            client.e2ee_manager.key_provider.set_key(ids[j], bytes.fromhex(args["keys"][j]), 0)
        audio = rtc.AudioSource(RATE, 1, queue_size_ms=200)
        video = rtc.VideoSource(WIDTH, HEIGHT)
        stack.push_async_callback(audio.aclose)
        stack.push_async_callback(video.aclose)
        await publish(client, audio, video)
        stopped = asyncio.Event()
        async with asyncio.TaskGroup() as sending:
            writer = sending.create_task(capture(seat, audio, video, stopped))
            try:
                print("published", flush=True)
                await expect("subscribe")
                tracks = await subscribe(client, ids, seat)
                print("subscribed", flush=True)
                await expect("measure")
                tasks = []
                reporter = asyncio.create_task(diagnose_video(tasks, states))
                try:
                    async with asyncio.TaskGroup() as checks:
                        for j in neighbours(seat):
                            pub = tracks[j, CAMERA]
                            tasks.append((checks.create_task(check_video(pub.track, j)), pub))
                finally:
                    reporter.cancel()
                    await asyncio.gather(reporter, return_exceptions=True)
                print("video", flush=True)
                # Keep all 21 tracks subscribed. Decode one PCM stream per seat.
                for offset in range(1, len(SEATS)):
                    j = (seat + offset) % len(SEATS)
                    await check_audio(tracks[j, MIC].track, j)
                print("audio", flush=True)
                await expect("confirm")
                require(not writer.done() and client.isconnected() and client.e2ee_manager.enabled)
                require(len(tracks) == 21 and all(pub.track is not None and pub.encryption_type == rtc.EncryptionType.GCM
                                                 for pub in tracks.values()))
                print("confirmed", flush=True)
                await expect("leave")
            finally:
                stopped.set()
    print("left", flush=True)


async def exercise(media, room):
    from vellivex_conference import identity_for
    url = media.url.replace("http://", "ws://")
    ids = [identity_for(f"@caller{i}:localhost", f"test{i}") for i in range(21)]
    keys = [secrets.token_hex(32) for _ in SEATS]
    workers = []

    def send(worker, value):
        worker.stdin.write((value + "\n").encode())

    async def barrier(stage, command=None, group=None, limit=30):
        group = workers if group is None else group
        done = set()

        async def check(index, worker):
            if command:
                send(worker, command)
            while True:
                report = await worker.stdout.readline()
                if report == (stage + "\n").encode():
                    done.add(index)
                    return
                # Reject unexpected output. Only pass through numeric diagnostics.
                if not report.startswith(b"Video waiting:"):
                    raise AssertionError("Worker failed before its next checkpoint")
                print("Delayed camera counters", [int(x) for x in report.split() if x.isdigit()], flush=True)

        try:
            async with asyncio.timeout(limit):
                async with asyncio.TaskGroup() as group_tasks:
                    for i, proc in enumerate(group):
                        group_tasks.create_task(check(i, proc))
        finally:
            print(f"Media checkpoint {stage}: {len(done)}/{len(group)}", flush=True)

    try:
        # Separate native WebRTC engines and callback queues, as on separate phones.
        for _ in SEATS:
            workers.append(await asyncio.create_subprocess_exec(
                sys.executable, __file__, "--peer", stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL, env={**os.environ, "TOKIO_WORKER_THREADS": "2"}))
        await barrier("ready")
        for i, worker in enumerate(workers):
            send(worker, json.dumps(dict(seat=i, url=url, ids=ids[:20], keys=keys, ticket=media.token(room, ids[i]))))
        await barrier("joined")
        roster = await wait_roster(media, room, ids[:20])
        await barrier("published", "publish")
        # Stagger the negotiation bursts. All 20 publishers remain active.
        for worker in workers:
            send(worker, "subscribe")
            await asyncio.sleep(.2)
        await barrier("subscribed")
        print("Checking 40 moving video paths and 380 audio paths", flush=True)
        await barrier("video", "measure")
        await barrier("audio")
        await barrier("confirmed", "confirm")
        require(await wait_roster(media, room, ids[:20]) == roster)
        print("Testing the 21st seat at capacity", flush=True)
        extra = rtc.Room()
        ticket = media.token(room, ids[20])
        try:
            await connect(extra, url, ticket)
        except rtc.ConnectError:
            pass
        else:
            raise AssertionError("A 21st caller joined a full room")
        finally:
            await extra.disconnect()
        require(await wait_roster(media, room, ids[:20]) == roster)
        print("Reusing the refused ticket after one caller leaves", flush=True)
        await barrier("left", "leave", workers[-1:], limit=10)
        await wait_roster(media, room, ids[:19])
        replacement = rtc.Room()
        try:
            await connect(replacement, url, ticket)
            current = await wait_roster(media, room, ids[:19] + [ids[20]])
            require(all(current[user] == roster[user] for user in ids[:19]))
        finally:
            await replacement.disconnect()
        await barrier("left", "leave", workers[:-1])
    finally:
        for worker in workers:
            if worker.returncode is None:
                try:
                    worker.kill()
                except ProcessLookupError:
                    pass
        await asyncio.gather(*(worker.wait() for worker in workers))


async def run(media, process):
    from vellivex_conference import ROOM_PREFIX
    async with asyncio.timeout(10):
        while process.poll() is None:
            try:
                await asyncio.to_thread(media.request, "rooms")
                break
            except (aiohttp.ClientConnectionError, OSError):
                await asyncio.sleep(.1)
        else:
            raise RuntimeError("The loopback SFU exited")
    print("Creating a dedicated 20-seat media room", flush=True)
    room = ROOM_PREFIX + secrets.token_hex(8)
    await asyncio.to_thread(media.request, "create", name=room)
    try:
        async with asyncio.timeout(145):
            await exercise(media, room)
    finally:
        await asyncio.to_thread(media.request, "close", name=room)
    require(room not in await asyncio.to_thread(media.request, "rooms"))


@contextmanager
def service(command):
    with subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
        try:
            yield process
        finally:
            process.terminate()
            try:
                process.wait(5)
            except subprocess.TimeoutExpired:
                process.kill()


def wait_for_stun(process):
    # RFC 5389 Binding request. Verify a reply to this transaction before starting any media.
    request = bytes.fromhex("000100002112a442") + secrets.token_bytes(12)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.bind(("127.0.0.1", 0))
        client.settimeout(.25)
        for _ in range(20):
            require(process.poll() is None)
            client.sendto(request, ("127.0.0.1", 3478))
            try:
                reply, address = client.recvfrom(1024)
            except TimeoutError:
                continue
            if address == ("127.0.0.1", 3478) and reply[:2] == b"\x01\x01" and reply[4:20] == request[4:20]:
                return
    raise TimeoutError("Local STUN startup")


def main():
    if not os.environ.get("LIVEKIT_SERVER"):
        raise SystemExit("Requires LIVEKIT_SERVER")
    print("Verifying isolated media interface and routes", flush=True)
    verify_isolation()
    from vellivex_conference import PARTICIPANTS as server_limit, MediaServer
    require(server_limit == PARTICIPANTS == len(SEATS))
    # A failed SDK negotiation can log URLs, credentials and participant identifiers. Only emit fixed stages.
    logging.disable(logging.CRITICAL)
    with open(os.devnull, "w") as null:
        os.dup2(null.fileno(), 2)
    with tempfile.TemporaryDirectory() as scratch:
        config = prepare(Path(scratch) / "sfu", signal_port=port(socket.SOCK_STREAM), udp_port=port(socket.SOCK_DGRAM))
        # Keep HTTP, WS and STUN on loopback. Only the SFU's ICE media path
        # needs a non-loopback adapter, confined to the checked local /32.
        settings_file = config.parent / "livekit.yaml"
        settings = json.loads(settings_file.read_text())
        require(settings["bind_addresses"] == ["127.0.0.1"] and not settings["turn"]["enabled"])
        settings["rtc"].update(node_ip=MEDIA_IP, enable_loopback_candidate=False,
                               ips={"includes": [MEDIA_IP + "/32"]})
        settings_file.write_text(json.dumps(settings))
        media = MediaServer(json.loads(config.read_text()))
        command = [os.environ["LIVEKIT_SERVER"], "--config", str(settings_file)]
        # -n skips host configuration. Direct all coturn logs to the discarded stdout pipe.
        stun = ["turnserver", "-n", "--stun-only", "--listening-ip=127.0.0.1", "--listening-port=3478",
                "--relay-ip=127.0.0.1", "--no-cli", "--no-tcp", "--no-tls", "--no-dtls", "--log-file=stdout",
                f"--pidfile={scratch}/stun.pid", f"--userdb={scratch}/stun.db"]
        print("Checking loopback STUN", flush=True)
        with service(stun) as responder:
            wait_for_stun(responder)
            print("Starting the isolated conference server", flush=True)
            with service(command) as process:
                asyncio.run(run(media, process))
            require(responder.poll() is None)
    print("PASS: 20 simultaneous publishers, 380 audio and 40 video paths, overflow refused, seat reused")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["--peer"]:
            logging.disable(logging.CRITICAL)
            asyncio.run(peer())
        else:
            require(len(sys.argv) == 1)
            main()
    except Exception as error:
        while isinstance(error, BaseExceptionGroup):
            error = error.exceptions[0]
        lines = []
        trace = error.__traceback__
        while trace:
            if trace.tb_frame.f_code.co_filename == __file__:
                lines.append(trace.tb_lineno)
            trace = trace.tb_next
        print(f"FAIL: isolated conference media check ({type(error).__name__}, lines {lines})")
        raise SystemExit(1) from None
