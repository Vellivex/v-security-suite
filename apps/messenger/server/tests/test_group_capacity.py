# SPDX-License-Identifier: GPL-3.0-or-later
import json
from pathlib import Path
import sqlite3
import stat
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import NOT_SPAM

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER))
sys.path.insert(0, str(SERVER / "deploy"))

from vellivex_group_capacity import ENCRYPTION, MessengerGroupCapacity
from stage_group_capacity import CAPACITY_MODULE, capacity_config, stage


class RoomCapacityTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE current_state_events (room_id TEXT, type TEXT, state_key TEXT, membership TEXT, event_id TEXT);
            CREATE TABLE local_current_membership (room_id TEXT, user_id TEXT, membership TEXT);
            CREATE TABLE event_json (event_id TEXT, json TEXT);
        """)
        async def interaction(name, function, *args):
            return function(self.db.cursor(), *args)
        self.api = Mock()
        self.api.run_db_interaction = interaction
        self.api.server_name = "test"
        self.api.get_room_state = AsyncMock(return_value={
            ("m.room.encryption", ""): SimpleNamespace(content={"algorithm": ENCRYPTION}),
            ("m.room.join_rules", ""): SimpleNamespace(content={"join_rule": "invite"}),
        })
        self.guard = MessengerGroupCapacity({}, self.api)
        self.creator = SimpleNamespace(user=SimpleNamespace(to_string=lambda: "@creator:test"))
        self.peers = [f"@peer{i}:test" for i in range(99)]
        self.room = {"name": "Group", "preset": "private_chat", "initial_state": [
            {"type": "m.room.encryption", "state_key": "", "content": {"algorithm": ENCRYPTION}},
        ]}

    def member(self, room, user, membership):
        self.db.execute("INSERT INTO current_state_events VALUES (?, 'm.room.member', ?, ?, NULL)", (room, user, membership))
        self.db.execute("INSERT INTO local_current_membership VALUES (?,?,?)", (room, user, membership))

    def direct(self, peer, rule="invite", algorithm=ENCRYPTION):
        for event_type, content in [("m.room.encryption", {"algorithm": algorithm}), ("m.room.join_rules", {"join_rule": rule})]:
            event_id = peer + event_type
            self.db.execute("INSERT INTO event_json VALUES (?, ?)", (event_id, json.dumps({"content": content})))
            self.db.execute("INSERT INTO current_state_events VALUES (?, ?, '', NULL, ?)", (peer, event_type, event_id))
        self.member(peer, peer, "join")
        self.member(peer, "@creator:test", "join")

    async def create(self, peers, **overrides):
        return await self.guard.on_create_room(self.creator, {**self.room, "invite": peers, **overrides}, False)

    async def test_bulk_creation_counts_creator_and_requires_two_person_encrypted_contact(self):
        await self.create(self.peers[:10])  # Usual small batches retain normal Synapse checks.
        with self.assertRaises(SynapseError):
            await self.create(self.peers)
        for peer in self.peers:
            self.direct(peer)
        await self.create(self.peers[:-1])  # 99 people.
        await self.create(self.peers)       # 100 people.
        with self.assertRaises(SynapseError):
            await self.create(self.peers + ["@extra:test"])
        with self.assertRaises(SynapseError):
            await self.create(self.peers[:-1] + [self.peers[0]])
        for overrides in ({"visibility": "public"}, {"initial_state": []}, {"is_direct": True},
                          {"invite_3pid": [{}]}):
            with self.assertRaises(SynapseError):
                await self.create(self.peers[:11], **overrides)
        # A previously left member no longer occupies a direct conversation.
        self.member(self.peers[0], "@old:test", "leave")
        await self.create(self.peers)
        # Another outstanding invite means that room cannot establish this pair as direct contacts.
        self.member(self.peers[0], "@other:test", "invite")
        with self.assertRaises(SynapseError):
            await self.create(self.peers)

    async def test_reserved_seats_and_existing_oversize_room(self):
        room = "!group:test"
        self.member(room, "@creator:test", "join")
        for peer in self.peers[:-1]:
            self.member(room, peer, "join")
        self.assertEqual(await self.guard.user_may_invite("@creator:test", self.peers[-1], room), NOT_SPAM)
        self.member(room, self.peers[-1], "invite")  # 99 joined plus one reserved seat.
        for user in ("@new:test", "@left:test"):
            self.assertEqual(await self.guard.user_may_invite("@creator:test", user, room), Codes.FORBIDDEN)
            self.assertEqual(await self.guard.user_may_join_room(user, room, False), Codes.FORBIDDEN)
        self.assertEqual(await self.guard.user_may_join_room(self.peers[-1], room, True), NOT_SPAM)
        self.assertEqual(await self.guard.user_may_join_room(self.peers[0], room, False), NOT_SPAM)
        # Historical rooms over 100 can complete an already-reserved seat.
        self.member(room, "@legacy:test", "join")
        self.assertEqual(await self.guard.user_may_join_room(self.peers[-1], room, True), NOT_SPAM)
        self.assertEqual(await self.guard.user_may_invite("@creator:test", "@late:test", room), Codes.FORBIDDEN)
        # Other types of room retain their Matrix policy.
        self.api.get_room_state.return_value = {}
        self.assertEqual(await self.guard.user_may_invite("@creator:test", "@late:test", room), NOT_SPAM)


class StageCapacityTests(unittest.TestCase):
    def setUp(self):
        self.source = {"modules": [{"module": "vellivex_email_auth.EmailCodeModule",
                                    "config": {"hardened_billing": {"example": True}}}],
                       "federation_domain_whitelist": [],
                       "rc_invites": {"per_issuer": {"burst_count": 4}, "per_room": {"per_second": 0.2}},
                       "listeners": [{"resources": [{"names": ["client"]}]}]}

    def test_stage_existing_configuration_is_private_preserves_other_fields_and_is_idempotent(self):
        with TemporaryDirectory() as scratch:
            old, new = (Path(scratch) / name for name in ("old", "candidate"))
            old.write_text(json.dumps(self.source))
            old.chmod(0o600)
            stage(old, new)
            self.assertEqual(json.loads(old.read_text()), self.source)
            self.assertEqual(stat.S_IMODE(new.stat().st_mode), 0o600)
            changed = json.loads(new.read_text())
            self.assertEqual(capacity_config(changed), changed)
            self.assertEqual(changed["modules"].pop(), {"module": CAPACITY_MODULE, "config": {}})
            self.assertEqual(changed["rc_invites"]["per_room"].pop("burst_count"), 99)
            self.assertEqual(changed, self.source)
            with self.assertRaises(FileExistsError):
                stage(old, old)

    def test_custom_limit_or_topology_is_preserved_for_review(self):
        for updates in ({"rc_invites": {"per_room": {"burst_count": 3}}}, {"worker_app": "worker"},
                        {"federation_domain_whitelist": None}, {"modules": []}):
            with self.assertRaises(ValueError):
                capacity_config({**self.source, **updates})


if __name__ == "__main__":
    unittest.main()
