# SPDX-License-Identifier: GPL-3.0-or-later
"""Private admission uses an expiring call capability and current signed devices only."""
import secrets
import time
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from synapse.api.errors import SynapseError
from vellivex_conference import ConferenceAuthority, PRIVATE_INVITES, private_slot_current
from vellivex_group_calls import Participant


def invitation(expires=None):
    expires = expires if expires is not None else int(time.time() * 1000) + 3_600_000
    return f"vpc1.{expires}.{secrets.token_urlsafe(32)}"


class PrivateConferenceTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.api = Mock()
        self.relay = SimpleNamespace(api=self.api)
        self.config = dict(service_url="https://service.invalid", sfu_url="wss://service.invalid",
                           max_rooms=1, volatile_membership=True, private_invites=True)
        self.media = Mock()
        self.media.token.return_value = "opaque"
        self.auth = ConferenceAuthority(self.relay, self.config, media=self.media)
        self.rooms = {}
        self.auth.rpc = AsyncMock(side_effect=self.rpc)
        self.api.run_db_interaction = AsyncMock(side_effect=lambda name, check: check(None))
        self.trusted = {Participant(f"@p{n}:fixture.invalid", "test", n, bytes([n])): ("master", "self")
                        for n in range(1, 22)}
        self.actors = list(self.trusted)
        stub = patch("vellivex_conference.device_chain", side_effect=lambda txn, actor: self.trusted.get(actor))
        stub.start()
        self.addCleanup(stub.stop)
        self.slot = invitation()

    def rpc(self, operation, name=None):
        if operation == "rooms":
            return set(self.rooms)
        if operation == "create":
            self.assertNotIn(name, self.rooms)
            self.rooms[name] = {}
            return "RM_a"
        if operation == "close":
            del self.rooms[name]
            return None
        self.assertEqual(operation, "roster")
        return dict(self.rooms[name])

    async def ticket(self, actor, slot=None, authority=None):
        call = self.auth if authority is None else authority
        return await call.handle("token", dict(room_id=self.slot if slot is None else slot,
            slot_id="m.call#ROOM", member_id=actor.user + ":" + actor.device,
            url=self.config["sfu_url"]), actor)

    async def occupy(self, actor):
        self.assertEqual(await self.ticket(actor), {"jwt": "opaque"})
        call = self.auth.sessions[self.slot]
        self.rooms[call.name][call.grants[actor.user].identity] = "PA_" + str(actor.token_id)
        return call

    async def attendance(self, actor):
        return await self.auth.handle("devices", {"room": self.slot}, actor)

    async def test_capability_explicit_bounded_and_local(self):
        self.assertEqual(self.auth.capabilities()["privateInvites"], PRIVATE_INVITES)
        disabled = dict(self.config)
        del disabled["private_invites"]
        previous = ConferenceAuthority(self.relay, disabled, media=self.media)
        self.assertNotIn("privateInvites", previous.capabilities())
        with self.assertRaises(SynapseError):
            await self.ticket(self.actors[0], authority=previous)
        for change in (dict(volatile_membership=False), dict(max_rooms=2),
                       dict(sfu_url="wss://elsewhere.invalid"), dict(private_invites="true")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                ConferenceAuthority(self.relay, {**self.config, **change}, media=self.media)

    async def test_malformed_expired_and_unbounded_invitations_cannot_consume_capacity(self):
        now = int(time.time() * 1000)
        for slot in ("vpc1.", "vpc2." + self.slot[5:], self.slot[:-1] + "+", self.slot[:-1] + "B",
                     self.slot + "=", self.slot + "\n", invitation(now - 1),
                     invitation(now + 3_700_000), {}, 1234):
            self.assertFalse(private_slot_current(slot))
            with self.assertRaises(SynapseError):
                await self.ticket(self.actors[0], slot=slot)
        self.assertFalse(self.auth.sessions)
        self.api.get_room_state.assert_not_called()
        self.media.token.assert_not_called()

    async def test_twenty_signed_callers_share_one_unlinked_conference(self):
        for actor in self.actors[:20]:
            call = await self.occupy(actor)
        for actor in self.actors[:20]:
            self.assertEqual(len((await self.attendance(actor))["devices"]), 20)
        for slot in (self.slot, invitation()):
            with self.assertRaises(SynapseError) as denied:
                await self.ticket(self.actors[20], slot)
            self.assertEqual(denied.exception.code, 429)
        self.assertEqual(len(call.grants), 20)
        self.assertEqual(len(self.rooms), 1)
        self.assertEqual(self.media.token.call_count, 20)
        self.assertNotIn(self.slot, repr(self.media.mock_calls))
        self.assertNotIn(self.slot, repr(self.auth.rpc.mock_calls))
        self.api.get_room_state.assert_not_called()
        self.api._store.get_room_summary.assert_not_called()
        del self.rooms[call.name][call.grants[self.actors[0].user].identity]
        await self.occupy(self.actors[20])
        self.assertEqual(len((await self.attendance(self.actors[20]))["devices"]), 20)
        self.assertEqual((await self.attendance(self.actors[0]))["devices"], [])

    async def test_not_connected_not_signed_and_revoked_devices(self):
        first, observer, revoked = self.actors[:3]
        del self.trusted[revoked]
        with self.assertRaises(SynapseError):
            await self.ticket(revoked)
        self.assertFalse(self.auth.sessions)
        call = await self.occupy(first)
        with self.assertRaises(SynapseError):
            await self.attendance(observer)
        await self.ticket(observer)
        self.assertEqual((await self.attendance(observer))["devices"], [])
        self.trusted[first] = ("changed", "self")
        with self.assertRaises(SynapseError):
            await self.attendance(first)
        self.assertTrue(call.retired)
        self.assertFalse(self.rooms)

    async def test_expiry_retires_active_room_and_invalidates_pending_grants(self):
        first, second = self.actors[:2]
        call = await self.occupy(first)
        await self.ticket(second)
        with patch("vellivex_conference.time.time", return_value=time.time() + 3601):
            await self.auth.sweep()
            with self.assertRaises(SynapseError):
                await self.ticket(first)
        self.assertTrue(call.retired)
        self.assertFalse(call.grants)
        self.assertFalse(self.auth.sessions)
        self.assertFalse(self.rooms)


if __name__ == "__main__":
    unittest.main()
