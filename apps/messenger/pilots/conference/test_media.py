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
import tempfile

import aiohttp
from livekit import rtc
import numpy as np

from loopback import prepare
from vellivex_conference import MediaServer, PARTICIPANTS, ROOM_PREFIX, identity_for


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


async def verify_paths(routes, state_counts):
    # All senders and subscriptions stay live. Bound Python PCM copies to 20 streams at a time.
    print("Checking 40 moving video paths", flush=True)
    tasks = []
    reporter = asyncio.create_task(diagnose_video(tasks, state_counts))
    try:
        async with asyncio.TaskGroup() as checks:
            for i in SEATS:
                for j in neighbours(i):
                    pub = routes[i][j, CAMERA]
                    tasks.append((checks.create_task(check_video(pub.track, j)), pub))
    finally:
        reporter.cancel()
        await asyncio.gather(reporter, return_exceptions=True)
    print("Checking 380 audio paths", flush=True)
    for offset in range(1, PARTICIPANTS):
        async with asyncio.TaskGroup() as checks:
            for i in SEATS:
                j = (i + offset) % PARTICIPANTS
                checks.create_task(check_audio(routes[i][j, MIC].track, j))
        if offset % 5 == 0 or offset == PARTICIPANTS - 1:
            print(f"Audio paths verified: {offset * PARTICIPANTS}/380", flush=True)
    require(all(pub.track is not None and pub.encryption_type == rtc.EncryptionType.GCM
                for route in routes for pub in route.values()))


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


async def exercise(media, room):
    url = media.url.replace("http://", "ws://")
    ids = [identity_for(f"@caller{i}:localhost", f"test{i}") for i in range(21)]
    clients = [rtc.Room() for _ in SEATS]
    keys = [secrets.token_bytes(32) for _ in SEATS]

    state_counts = Counter()

    def count_state(_participant, state):
        state_counts[int(state)] += 1

    async def connect(client, ticket):
        client.on("e2ee_state_changed", count_state)
        options = rtc.RoomOptions(auto_subscribe=False, encryption=rtc.E2EEOptions(), connect_timeout=8,
            rtc_config=rtc.RtcConfiguration(ice_servers=[rtc.IceServer(urls=["stun:127.0.0.1:3478"])]))
        await client.connect(url, ticket, options)
        require(client.e2ee_manager.enabled)

    async with AsyncExitStack() as resources:
        print("Joining 20 synthetic callers", flush=True)
        try:
            async with asyncio.TaskGroup() as joining:
                for i, client in enumerate(clients):
                    resources.push_async_callback(client.disconnect)
                    joining.create_task(connect(client, media.token(room, ids[i])))
        except* rtc.ConnectError as errors:
            count = sum(client.isconnected() for client in clients)
            print(f"Initial connection failed: {count}/20 connected, {len(errors.exceptions)} rejected or timed out",
                  flush=True)
            raise
        print("Checking all 20 active media seats", flush=True)
        roster = await wait_roster(media, room, ids[:20])
        print("Publishing 20 encrypted audio and video pairs", flush=True)
        sources = []
        for i, client in enumerate(clients):
            # Synthetic keys stay in this process. Android's authenticated key exchange is tested separately.
            for j in SEATS:
                client.e2ee_manager.key_provider.set_key(ids[j], keys[j], 0)
            sources.append((rtc.AudioSource(RATE, 1, queue_size_ms=200), rtc.VideoSource(WIDTH, HEIGHT)))
            for source in sources[-1]:
                resources.push_async_callback(source.aclose)
        async with asyncio.TaskGroup() as publishing:
            for i in SEATS:
                publishing.create_task(publish(clients[i], *sources[i]))
        print("Subscribing to all other microphones and two cameras per seat", flush=True)
        async with asyncio.TaskGroup() as sending:
            stopped = asyncio.Event()
            for i in SEATS:
                sending.create_task(capture(i, *sources[i], stopped))
            try:
                async with asyncio.timeout(60):
                    async with asyncio.TaskGroup() as subscribers:
                        routes = [subscribers.create_task(subscribe(clients[i], ids, i)) for i in SEATS]
                    await verify_paths([route.result() for route in routes], state_counts)
                require(await wait_roster(media, room, ids[:20]) == roster)
                print("Testing the 21st seat at capacity", flush=True)
                extra = rtc.Room()
                resources.push_async_callback(extra.disconnect)
                ticket = media.token(room, ids[20])
                try:
                    await connect(extra, ticket)
                except rtc.ConnectError:
                    pass
                else:
                    raise AssertionError("A 21st caller joined a full room")
                require(await wait_roster(media, room, ids[:20]) == roster)
            finally:
                stopped.set()

        # A connection error alone is insufficient. The very same signed ticket must work once a seat frees.
        print("Reusing the refused ticket after one caller leaves", flush=True)
        await clients[-1].disconnect()
        await wait_roster(media, room, ids[:19])
        replacement = rtc.Room()
        resources.push_async_callback(replacement.disconnect)
        await connect(replacement, ticket)
        current = await wait_roster(media, room, ids[:19] + [ids[20]])
        require(all(current[user] == roster[user] for user in ids[:19]))


async def run(media, process):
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
        async with asyncio.timeout(120):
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
    require(PARTICIPANTS == len(SEATS))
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
