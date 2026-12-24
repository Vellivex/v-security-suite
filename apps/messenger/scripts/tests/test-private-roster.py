#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Negative controls for the server-side Android private group check."""
import base64
import hashlib
import json
from pathlib import Path
import runpy
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

checks = runpy.run_path(str(Path(__file__).resolve().parents[1] / "check-private-roster.py"))
inspect = checks["inspect"]


class PrivateRosterInspection(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE rooms(room_id TEXT);
            CREATE TABLE event_json(room_id TEXT, json TEXT);
            CREATE TABLE account_data(account_data_type TEXT, content TEXT);
            CREATE TABLE room_account_data(room_id TEXT, content TEXT);
            CREATE TABLE device_inbox(message_json TEXT);
            CREATE TABLE local_media_repository(upload_name TEXT);
        """)
        self.owner, self.a, self.b = [f"@{name}:vellivex-dev.local" for name in ("owner", "a", "b")]
        self.fixture = {
            "owner": self.owner, "contacts": {"!one": self.a, "!two": self.b},
            "private": ["private-id", "private title", "encrypted text", "second message", "private.tag"],
        }
        for room, peer in self.fixture["contacts"].items():
            self.db.execute("INSERT INTO rooms VALUES (?)", (room,))
            self.event(room, self.owner, "m.room.encryption", {"algorithm": "m.megolm.v1.aes-sha2"}, "")
            for account in (self.owner, peer):
                self.event(room, account, "m.room.member", {"membership": "join"}, account)
                self.event(room, account, "m.room.encrypted", {"algorithm": "m.megolm.v1.aes-sha2",
                                                                "ciphertext": "test-data"})

    def event(self, room, actor, kind, content, key=None):
        value = {"sender": actor, "type": kind, "content": content}
        if key is not None:
            value["state_key"] = key
        self.db.execute("INSERT INTO event_json VALUES (?,?)", (room, json.dumps(value)))

    def test_direct_only(self):
        self.assertEqual(inspect(self.db, self.fixture), 4)

    def test_independent_members_require_exactly_their_own_pair(self):
        self.fixture["peerRoom"] = "!third"
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)
        self.db.execute("INSERT INTO rooms VALUES ('!third')")
        self.event("!third", self.a, "m.room.encryption", {"algorithm": "m.megolm.v1.aes-sha2"}, "")
        for account in (self.a, self.b):
            self.event("!third", account, "m.room.member", {"membership": "join"}, account)
            self.event("!third", account, "m.room.encrypted",
                       {"algorithm": "m.megolm.v1.aes-sha2", "ciphertext": "protected"})
        self.assertEqual(inspect(self.db, self.fixture), 6)
        self.event("!third", self.a, "m.room.member", {"membership": "invite"}, self.owner)
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_independent_members_cannot_reuse_a_creator_room(self):
        self.fixture["peerRoom"] = "!one"
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_third_room(self):
        self.db.execute("INSERT INTO rooms VALUES ('!third')")
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_temporary_invitee_who_was_removed(self):
        for action in ("invite", "leave"):
            self.event("!one", self.owner, "m.room.member", {"membership": action}, self.b)
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_title_in_room_state(self):
        self.event("!one", self.owner, "m.room.name", {"name": "private title"}, "")
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_roster_tag_beside_ciphertext(self):
        self.event("!two", self.owner, "m.room.encrypted",
                   {"ciphertext": "test", "algorithm": "m.megolm.v1.aes-sha2", "private.tag": "info"})
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_cleartext_timeline(self):
        self.event("!two", self.owner, "m.room.message", {"body": "plain text"})
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_account_data_even_with_json_escaping(self):
        self.db.execute("INSERT INTO account_data VALUES ('type', ?)", (r'{"v":"private\u002did"}',))
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_ordinary_direct_map_allowed_but_untagged_roster_rejected(self):
        direct = {user: [room] for room, user in self.fixture["contacts"].items()}
        self.db.execute("INSERT INTO account_data VALUES ('m.direct', ?)", (json.dumps(direct),))
        self.assertEqual(inspect(self.db, self.fixture), 4)
        self.db.execute("INSERT INTO account_data VALUES ('type', ?)", (json.dumps({"items": [self.b, self.a]}),))
        with self.assertRaisesRegex(ValueError, "Explicit guest list"):
            inspect(self.db, self.fixture)

    def test_device_inbox(self):
        self.db.execute("INSERT INTO device_inbox VALUES (?)", (json.dumps({"body": "second message"}),))
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_empty_event_history(self):
        self.db.execute("DELETE FROM event_json")
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_file_name(self):
        self.db.execute("INSERT INTO local_media_repository VALUES ('private title.txt')")
        with self.assertRaises(ValueError):
            inspect(self.db, self.fixture)

    def test_plain_or_missing_file(self):
        marker = "Confidential test document"
        self.fixture["fixtureFile"] = marker
        self.fixture["private"].append(marker)
        uploaded = bytes(range(len(marker)))
        self.fixture["ciphertextSha256"] = base64.b64encode(hashlib.sha256(uploaded).digest()).decode().rstrip("=")
        with TemporaryDirectory() as path:
            folder = Path(path)
            with self.assertRaises(ValueError):
                checks["inspect_upload"](folder, self.fixture)
            (folder / "file").write_bytes(marker.encode())
            with self.assertRaises(ValueError):
                checks["inspect_upload"](folder, self.fixture)
            (folder / "file").write_bytes(bytes(len(marker)))
            with self.assertRaisesRegex(ValueError, "checksum"):
                checks["inspect_upload"](folder, self.fixture)
            (folder / "file").write_bytes(uploaded)
            checks["inspect_upload"](folder, self.fixture)

    def test_malformed_input_never_logs_fixture_values_or_paths(self):
        tool = Path(__file__).resolve().parents[1] / "check-private-roster.py"
        with TemporaryDirectory() as path:
            result = subprocess.run([sys.executable, str(tool), str(Path(path) / "private-path")],
                input="private-user", capture_output=True, text=True, check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertRegex(result.stdout, "^FAIL ")
        self.assertNotIn("private-", result.stdout)
        self.assertFalse(result.stderr)


if __name__ == "__main__":
    unittest.main()
