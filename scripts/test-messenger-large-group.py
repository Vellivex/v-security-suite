#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify a 100-member private group on a fresh loopback Synapse.

Run with the pinned server requirements and the test-only python-olm==3.2.16.
All accounts, API credentials, encryption keys, and content are generated locally.
"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

import olm

SERVER = Path(__file__).resolve().parents[1] / "apps/messenger/server"
sys.path.insert(0, str(SERVER))
from dev_server import configure  # noqa: E402

MATRIX = "/_matrix/client/v3/"
REGISTER = "/_synapse/admin/v1/register"
MEGOLM = "m.megolm.v1.aes-sha2"
OLM = "m.olm.v1.curve25519-aes-sha2"
DEVICE = "SYNTHETIC"


def request(origin, method, path, body=None, session=None, expected=200):
    data = None if body is None else json.dumps(body).encode()
    headers = {"Accept": "application/json", "Content-Type": "application/json"}
    if session:
        headers["Authorization"] = "Bearer " + session["access_token"]
    req = Request(origin + path, data=data, headers=headers, method=method)
    try:
        with urlopen(req, timeout=90) as response:
            status, payload = response.status, json.load(response)
    except HTTPError as error:
        status, payload = error.code, json.load(error)
    if expected is None:
        return status, payload
    if status != expected:
        raise AssertionError(f"{method} {path.split('?')[0]} returned {status}, expected {expected}: {payload.get('errcode')}")
    return payload


@contextmanager
def test_server():
    with tempfile.TemporaryDirectory() as tmp:
        state = Path(tmp)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        config_path = configure(state, port)
        cfg = json.loads(config_path.read_text())
        # Provision synthetic devices and accelerate fixture setup. Preserve the
        # shipping per-room invite setting: a single 99-invite create must work.
        assert cfg["rc_invites"]["per_room"]["burst_count"] == 99
        cfg.update(registration_shared_secret=secrets.token_hex(32), bcrypt_rounds=4)
        burst = {"per_second": 100, "burst_count": 300}
        for rate in ("rc_room_creation", "rc_message", "rc_joins_per_room", "rc_registration"):
            cfg[rate] = burst
        cfg["rc_joins"] = {"local": burst}
        cfg["rc_invites"]["per_user"] = burst
        cfg["rc_invites"]["per_issuer"] = burst
        config_path.write_text(json.dumps(cfg))
        process = subprocess.Popen(
            [sys.executable, "-m", "synapse.app.homeserver", "--config-path", str(config_path)],
            cwd=state, env={**os.environ, "PYTHONPATH": str(SERVER)},
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            origin = f"http://127.0.0.1:{port}"
            for _ in range(150):
                if process.poll() is not None:
                    raise RuntimeError("The isolated Synapse stopped at startup.")
                try:
                    request(origin, "GET", "/_matrix/client/versions")
                    break
                except URLError:
                    time.sleep(.2)
            else:
                raise RuntimeError("The isolated Synapse did not become ready.")
            yield origin, cfg["registration_shared_secret"]
        finally:
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def register(origin, secret):
    username, password = "vx_" + secrets.token_hex(16), secrets.token_urlsafe(24)
    nonce = request(origin, "GET", REGISTER)["nonce"]
    value = "\0".join((nonce, username, password, "notadmin"))
    # This is Synapse's local fixture registration format. Each result is a
    # regular Matrix user with its own ordinary token, never a server admin.
    mac = hmac.new(secret.encode(), value.encode(), hashlib.sha1).hexdigest()
    return request(origin, "POST", REGISTER, {
        "nonce": nonce, "username": username, "password": password,
        "mac": mac, "admin": False, "device_id": DEVICE,
    })


def room_body(people, direct=False):
    body = {
        "visibility": "private", "preset": "private_chat", "is_direct": direct,
        "invite": [p["user_id"] for p in people],
        "power_level_content_override": {"invite": 100, "state_default": 100},
        "initial_state": [
            {"type": "m.room.encryption", "state_key": "", "content": {"algorithm": MEGOLM}},
            {"type": "m.room.join_rules", "state_key": "", "content": {"join_rule": "invite"}},
            {"type": "m.room.history_visibility", "state_key": "", "content": {"history_visibility": "joined"}},
        ],
    }
    if not direct:
        body["name"] = "Private capacity fixture"
    return body


def room_api(room):
    return MATRIX + "rooms/" + quote(room, safe="") + "/"


def verify_encrypted_roundtrip(origin, room, people, outsider):
    # The fixture pins each generated device key out of band (analogous to
    # having verified contacts). It tests real pairwise Olm delivery of the
    # Megolm room key, and real encrypted room-event fanout through Synapse.
    sender = people[0]
    sender_curve = olm.Account()
    sender_key = sender_curve.identity_keys["curve25519"]
    outbound = olm.OutboundGroupSession()
    own_reader = olm.InboundGroupSession(outbound.session_key)
    receivers, key_messages = [], {}
    for person in people[1:]:
        account = olm.Account()
        account.generate_one_time_keys(1)
        target_key = account.identity_keys["curve25519"]
        otk = next(iter(account.one_time_keys["curve25519"].values()))
        pair = olm.OutboundSession(sender_curve, target_key, otk)
        content = {"room_id": room, "algorithm": MEGOLM, "session_id": outbound.id,
                   "session_key": outbound.session_key}
        key_event = {"type": "m.room_key", "content": content, "sender": sender["user_id"],
                     "sender_device": sender["device_id"], "keys": {"ed25519": sender_curve.identity_keys["ed25519"]},
                     "recipient": person["user_id"], "recipient_keys": {"ed25519": account.identity_keys["ed25519"]}}
        envelope = pair.encrypt(json.dumps(key_event))
        key_messages[person["user_id"]] = {person["device_id"]: {
            "algorithm": OLM, "sender_key": sender_key,
            "ciphertext": {target_key: {"type": envelope.message_type, "body": envelope.ciphertext}},
        }}
        receivers.append((person, account))
    request(origin, "PUT", MATRIX + "sendToDevice/m.room.encrypted/share", {"messages": key_messages}, sender)
    clear = {"room_id": room, "type": "m.room.message",
             "content": {"msgtype": "m.text", "body": "capacity-" + secrets.token_hex(16)}}
    encrypted = {"algorithm": MEGOLM, "session_id": outbound.id,
                 "sender_key": sender_key, "device_id": sender["device_id"],
                 "ciphertext": outbound.encrypt(json.dumps(clear))}
    path = room_api(room)
    event_id = request(origin, "PUT", path + "send/m.room.encrypted/message", encrypted, sender)["event_id"]
    event_path = path + "event/" + quote(event_id, safe="")
    assert json.loads(own_reader.decrypt(
        request(origin, "GET", event_path, session=sender)["content"]["ciphertext"])[0]) == clear
    sync_filter = {"room": {"rooms": []}, "presence": {"types": []}, "account_data": {"types": []}}
    sync = MATRIX + "sync?" + urlencode({"filter": json.dumps(sync_filter), "timeout": "0"})

    def receive(item):
        person, account = item
        sync_result = request(origin, "GET", sync, session=person)
        inbox = [e for e in sync_result["to_device"]["events"]
                 if e["type"] == "m.room.encrypted" and e["sender"] == sender["user_id"]]
        assert len(inbox) == 1 and inbox[0]["content"]["sender_key"] == sender_key
        box = inbox[0]["content"]["ciphertext"][account.identity_keys["curve25519"]]
        assert box["type"] == 0
        message = olm.OlmPreKeyMessage(box["body"])
        session = olm.InboundSession(account, message, sender_key)
        key_event = json.loads(session.decrypt(message))
        assert key_event["recipient"] == person["user_id"] and key_event["sender"] == sender["user_id"]
        assert key_event["recipient_keys"]["ed25519"] == account.identity_keys["ed25519"]
        assert key_event["keys"]["ed25519"] == sender_curve.identity_keys["ed25519"]
        room_key = key_event["content"]
        assert room_key["room_id"] == room and room_key["algorithm"] == MEGOLM
        inbound = olm.InboundGroupSession(room_key["session_key"])
        event = request(origin, "GET", event_path, session=person)
        assert event["type"] == "m.room.encrypted" and event["sender"] == sender["user_id"]
        assert event["content"]["sender_key"] == sender_key and event["content"]["session_id"] == inbound.id
        assert json.loads(inbound.decrypt(event["content"]["ciphertext"])[0]) == clear

    with ThreadPoolExecutor(max_workers=6) as pool:
        list(pool.map(receive, receivers))
    outsider_status, _ = request(origin, "GET", event_path, session=outsider, expected=None)
    assert outsider_status in (403, 404), outsider_status


def run(origin, secret):
    with ThreadPoolExecutor(max_workers=4) as pool:
        people = list(pool.map(lambda _: register(origin, secret), range(101)))
    owner, candidates = people[0], people[1:]
    assert len({p["user_id"] for p in people}) == 101
    assert all(p.get("device_id") for p in people)
    create = MATRIX + "createRoom"
    request(origin, "POST", create, room_body(candidates[:11]), owner, expected=403)

    def joined_contact(person):
        dm = request(origin, "POST", create, room_body([person], direct=True), owner)["room_id"]
        request(origin, "POST", room_api(dm) + "join", {}, person)

    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(joined_contact, candidates))
    print("PASS 101 ordinary devices, 100 pre-existing private encrypted direct contacts", flush=True)
    request(origin, "POST", create, room_body(candidates), owner, expected=400)
    room = request(origin, "POST", create, room_body(candidates[:99]), owner)["room_id"]
    path = room_api(room)
    request(origin, "POST", path + "invite", {"user_id": candidates[-1]["user_id"]}, owner, expected=403)
    with ThreadPoolExecutor(max_workers=5) as pool:
        list(pool.map(lambda person: request(origin, "POST", path + "join", {}, person), candidates[:99]))
    def joined():
        return set(request(origin, "GET", path + "joined_members", session=owner)["joined"])
    assert joined() == {p["user_id"] for p in people[:100]}
    print("PASS one 99-invite create, exactly 100 joined including creator, rejected 101", flush=True)
    verify_encrypted_roundtrip(origin, room, people[:100], people[100])
    print("PASS real Olm keys and Megolm ciphertext read/decrypted by all 100 accounts, outsider denied", flush=True)
    released = people[99]
    request(origin, "POST", path + "leave", {}, released)
    assert len(joined()) == 99
    barrier = threading.Barrier(2)
    def race(person):
        barrier.wait(timeout=10)
        status, _ = request(origin, "POST", path + "invite", {"user_id": person["user_id"]}, owner, expected=None)
        return status, person
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(race, [released, people[100]]))
    assert sorted(status for status, _ in results) == [200, 403], [s for s, _ in results]
    winner = next(p for s, p in results if s == 200)
    loser = next(p for s, p in results if s == 403)
    request(origin, "POST", path + "join", {}, winner)
    assert len(joined()) == 100
    request(origin, "POST", path + "leave", {}, winner)
    request(origin, "POST", path + "invite", {"user_id": loser["user_id"]}, owner)
    request(origin, "POST", path + "join", {}, loser)
    assert len(joined()) == 100 and winner["user_id"] not in joined()
    print("PASS one concurrent final invite accepted, losing user could join only after a member left", flush=True)


if __name__ == "__main__":
    os.umask(0o077)
    with test_server() as server:
        run(*server)
