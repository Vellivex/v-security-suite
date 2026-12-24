#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the private-group fixture's complete Matrix event history, including old state.

Only use the disposable loopback fixture after stopping Synapse. Its three
accounts started with three direct chats and no group or shared room.
The earlier creator-forwarding fixture used two and is also checked in tests. This test
can observe explicit disclosure. It does not test timing or traffic analysis.
"""
from contextlib import closing
import base64
import hashlib
import json
from pathlib import Path
import sqlite3
import sys


class InspectionFailure(ValueError):
    """Only fixed, non-sensitive diagnostics may be shown in CI."""


def require(ok, reason):
    if not ok:
        raise InspectionFailure(reason)


def inspect(db, fixture):
    rooms = fixture["contacts"]
    owner = fixture["owner"]
    users = set(rooms.values()) | {owner}
    require(len(rooms) == 2 and len(users) == 3, "Expected two established direct contacts")
    require(all(peer.startswith("@") and peer.endswith(":vellivex-dev.local") for peer in users),
            "Only the synthetic loopback fixture is supported")
    pairs = {room: {owner, guest} for room, guest in rooms.items()}
    if "peerRoom" in fixture:
        peer_room = fixture["peerRoom"]
        require(isinstance(peer_room, str) and peer_room.startswith("!") and peer_room not in pairs,
                "Expected a distinct direct conversation between the two guests")
        pairs[peer_room] = users - {owner}
    hidden = fixture["private"]
    require(len(hidden) >= 5 and all(isinstance(item, str) and len(item) >= 8 for item in hidden),
            "Missing local group or message comparison value")

    def check_arrays(value):
        # A plain list of the two guests is a roster leak even without a
        # recognisable field name. Standard m.direct maps contacts to room IDs.
        if isinstance(value, list):
            names = {item for item in value if isinstance(item, str)}
            require(not set(rooms.values()).issubset(names), "Explicit guest list found outside encrypted data")
            for item in value:
                check_arrays(item)
        elif isinstance(value, dict):
            for item in value.values():
                check_arrays(item)

    def check_for_leak(value):
        # Also inspect decoded strings so JSON unicode escapes do not mask a match.
        if isinstance(value, bytes):
            value = value.decode("utf-8")
        if isinstance(value, str) and value.lstrip().startswith(("{", "[")):
            value = json.loads(value)
        check_arrays(value)
        text = json.dumps(value, ensure_ascii=False)
        require(not any(item in text for item in hidden), "Group field found outside an encrypted payload")
        return text

    observed = {row[0] for row in db.execute("SELECT room_id FROM rooms")}
    require(observed == set(pairs), "Test created a room outside the existing direct chats")
    members = {room: set() for room in pairs}
    authors = {room: set() for room in pairs}
    room_keys = set()
    events = 0
    for room, raw in db.execute("SELECT room_id, json FROM event_json"):
        require(room in pairs, "Unexpected room in persisted event history")
        event = json.loads(raw)
        pair = pairs[room]
        text = check_for_leak(event)
        require(not any(other in text for other in users - pair), "Foreign identity present in a direct event")
        require(event["sender"] in pair, "Sender outside direct pair")
        kind, content = event["type"], event["content"]
        if kind == "m.room.member":
            target = event["state_key"]
            require(target in pair, "Unexpected historical membership")
            if content["membership"] == "join":
                members[room].add(target)
        elif kind == "m.room.encryption":
            require(content["algorithm"] == "m.megolm.v1.aes-sha2", "Unexpected room encryption")
            room_keys.add(room)
        elif kind == "m.room.encrypted":
            require(content.get("ciphertext") and content.get("algorithm") == "m.megolm.v1.aes-sha2",
                    "Missing encrypted event body")
            authors[room].add(event["sender"])
            events += 1
        else:
            require("state_key" in event and kind in {
                "m.room.create", "m.room.power_levels", "m.room.join_rules", "m.room.history_visibility",
                "m.room.guest_access", "m.room.server_acl",
            }, "Unexpected room state or cleartext timeline event")
    require(room_keys == set(pairs), "A direct conversation was missing encryption state")
    for room, pair in pairs.items():
        require(members[room] == authors[room] == pair,
                "Both participants must have joined and submitted encrypted messages")

    # Matrix clients can also store out-of-band account data and device messages.
    for table in ("account_data", "room_account_data", "device_inbox", "local_media_repository"):
        for row in db.execute(f"SELECT * FROM {table}"):
            for value in row:
                check_for_leak(value)
    return events


def inspect_upload(directory, fixture):
    # This isolated suite uploads one small synthetic text file. Matrix v2
    # encryption preserves byte length. The Android recipients independently
    # verify the authenticated file descriptor and the decrypted contents.
    expected = fixture["fixtureFile"].encode("utf-8")
    require(len(expected) >= 20 and fixture["fixtureFile"] in fixture["private"], "Missing file marker")
    checksum = fixture["ciphertextSha256"]
    require(isinstance(checksum, str) and len(checksum) == 43, "Missing ciphertext checksum")
    found = False
    for file in directory.rglob("*"):
        if file.is_file():
            raw = file.read_bytes()
            require(expected not in raw, "Plaintext attachment found in server media storage")
            if len(raw) == len(expected):
                actual = base64.b64encode(hashlib.sha256(raw).digest()).decode("ascii").rstrip("=")
                found |= actual == checksum
    require(found, "No stored ciphertext matched both recipients' attachment checksum")


def main():
    path = Path(sys.argv[1]).resolve(strict=True)
    fixture = json.load(sys.stdin)
    require("peerRoom" in fixture, "Missing the two guests' direct chat")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        count = inspect(db, fixture)
    inspect_upload(path.parent / "media", fixture)
    print(f"PASS three direct rooms, {count} encrypted events, encrypted file, no shared room or explicit roster in checked data")


if __name__ == "__main__":
    try:
        main()
    except InspectionFailure as failure:
        print(f"FAIL {failure}")
        sys.exit(1)
    except Exception:
        # Never put a filename, SDK payload, room identifier or DB row in a report.
        print("FAIL Could not read the synthetic Android evidence or stopped Synapse database")
        sys.exit(1)
