# SPDX-License-Identifier: GPL-3.0-or-later
import asyncio
import base64
from io import BytesIO
import json
import secrets
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

from synapse.api.errors import SynapseError
from synapse.storage.roommember import MemberSummary
from synapse.types import create_requester

from vellivex_calls import BASE, CallRelay, CallResource, MAX_DATA, canonical


def b64(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def payload(size=36):
    return b64(secrets.token_bytes(size))


class CallsTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = 1000
        self.a, self.b, self.c = ["@vx_" + str(i) * 32 + ":example.test" for i in [1, 2, 3]]
        self.room = "!encrypted:example.test"
        self.id = payload(16)
        self.members = {self.a: "join", self.b: "join"}
        self.algorithm = "m.megolm.v1.aes-sha2"
        self.api = SimpleNamespace(register_web_resource=Mock(), looping_background_call=Mock(),
            get_user_by_req=AsyncMock(side_effect=lambda req: req.identity),
            is_mine=lambda user: user.domain == "example.test",
            get_room_state=AsyncMock(side_effect=self.state),
            _store=SimpleNamespace(get_room_summary=AsyncMock(side_effect=self.summary)), sleep=AsyncMock())
        self.api._auth = SimpleNamespace(get_access_token_from_request=lambda req: req.identity,
            get_user_by_access_token=AsyncMock(side_effect=lambda identity: identity))
        self.account_validity = SimpleNamespace(is_user_expired=AsyncMock(return_value=False))
        self.api._hs = SimpleNamespace(get_account_validity_handler=lambda: self.account_validity)
        self.api._store.get_user_locked_status = AsyncMock(return_value=False)
        self.relay = CallRelay(self.api, now=lambda: self.now)

    def summary(self, room):
        if room != self.room:
            return {}
        return {m: MemberSummary([(u, "$e") for u, member in self.members.items() if member == m],
                                 sum(n == m for n in self.members.values())) for m in set(self.members.values())}

    def state(self, room, keys):
        state = {("m.room.encryption", ""): SimpleNamespace(content={"algorithm": self.algorithm})} if self.algorithm else {}
        state.update({("m.room.member", u): SimpleNamespace(content={"membership": membership}) for u, membership in self.members.items()})
        return state

    def request(self, body, user, device="one", **attrs):
        return SimpleNamespace(args={}, content=BytesIO(json.dumps(body).encode()), getHeader=lambda _: "application/json",
            getClientAddress=lambda: SimpleNamespace(host="192.0.2.12"), setHeader=Mock(),
            identity=create_requester(user, access_token_id=5, device_id=device, **attrs))

    async def post(self, op, user, device="one", **fields):
        req = self.request({"id": self.id, **fields}, user, device)
        code, answer = await CallResource(self.relay, op)._async_render_POST(req)
        self.assertEqual(code, 200)
        req.setHeader.assert_any_call(b"Cache-Control", b"no-store")
        return answer

    async def create(self):
        return await self.post("create", self.a, room=self.room, peer=self.b)

    async def failure(self, code, operation):
        with self.assertRaises(SynapseError) as cm:
            await operation
        self.assertEqual(cm.exception.code, code)

    async def test_registration_and_two_party_exchange(self):
        self.assertEqual({c.args[0] for c in self.api.register_web_resource.call_args_list},
                         {BASE + p for p in ("create", "send", "poll", "end")})
        self.assertEqual(await self.create(), {})
        self.assertEqual(await self.create(), {})
        offer = payload()
        await self.post("send", self.a, data=offer)
        self.assertEqual(await self.post("poll", self.b, "other", after=0), {"events": [], "ended": False})
        self.assertIsNone(self.relay.calls[self.id].answering)
        accept = payload()
        await self.post("send", self.b, "accepted", data=accept)
        await self.failure(403, self.post("send", self.b, "other", data=payload()))
        await self.failure(403, self.post("poll", self.b, "other", after=0))
        expected = {"events": [{"seq": 1, "data": offer}], "ended": False}
        self.assertEqual(await self.post("poll", self.b, "accepted", after=0), expected)
        self.assertEqual(await self.post("poll", self.b, "accepted", after=0), expected)
        self.assertEqual((await self.post("poll", self.a, after=0))["events"], [{"seq": 1, "data": accept}])
        self.assertEqual(await self.post("end", self.b, "accepted"), {})
        self.assertEqual(await self.post("end", self.b, "accepted"), {})
        self.assertEqual(await self.post("poll", self.a, after=1), {"events": [], "ended": True})
        self.assertFalse(any(self.relay.calls[self.id].inbox))

    async def test_exact_encrypted_membership_and_rechecks(self):
        for extra in ["join", "invite"]:
            self.members[self.c] = extra
            await self.failure(403, self.create())
        self.members.pop(self.c)
        for mode in [None, "invalid"]:
            self.algorithm = mode
            await self.failure(403, self.create())
        self.algorithm = "m.megolm.v1.aes-sha2"
        await self.create()
        self.members[self.b] = "leave"
        await self.failure(403, self.post("send", self.a, data=payload()))
        self.assertIsNotNone(self.relay.calls[self.id].ended)

    async def test_extra_join_during_state_lookup_denies_and_discards_signals(self):
        await self.create()
        await self.post("send", self.a, data=payload())
        async def change(room, keys):
            prior = self.state(room, keys)
            self.members[self.c] = "join"
            return prior
        self.api.get_room_state.side_effect = change
        await self.failure(403, self.post("send", self.b, data=payload()))
        self.assertFalse(any(self.relay.calls[self.id].inbox))

    async def test_scope_no_binding_from_poll_and_peer_is_local(self):
        await self.failure(403, self.post("create", self.a, room=self.room, peer=self.a))
        await self.failure(403, self.post("create", self.a, room=self.room, peer=self.b.replace("example.test", "remote.test")))
        await self.create()
        for user, device in [(self.c, "one"), (self.a, "different")]:
            for op, fields in [("end", {}), ("send", {"data": payload()}), ("poll", {"after": 0})]:
                await self.failure(403, self.post(op, user, device, **fields))
        await self.post("poll", self.b, "other", after=0)
        self.assertIsNone(self.relay.calls[self.id].answering)
        request = self.request({"id": self.id}, self.a, device=None)
        await self.failure(403, CallResource(self.relay, "end")._async_render_POST(request))
        request = self.request({"id": self.id}, self.a, is_guest=True)
        await self.failure(403, CallResource(self.relay, "end")._async_render_POST(request))

    async def test_declining_unbound_invitation_discards_queued_offers(self):
        await self.create()
        await self.post("send", self.a, data=payload())
        self.assertEqual(await self.post("end", self.b, "declined"), {})
        self.assertEqual(await self.post("poll", self.a, after=0), {"events": [], "ended": True})
        await self.failure(403, self.post("send", self.b, "other", data=payload()))
        self.assertFalse(any(self.relay.calls[self.id].inbox))

    async def test_canonical_fields_bounded_buffers_and_cursor(self):
        await self.create()
        for value in ["", "A", "Q==", "!!!!!!", b64(b"tiny"), "A" * (MAX_DATA + 1), payload() + "="]:
            await self.failure(400, self.post("send", self.a, data=value))
        for after in [-1, True, 1.5, 4, "0", 1]:
            await self.failure(400, self.post("poll", self.a, after=after))
        req = self.request({"id": self.id, "after": 0}, self.a)
        req.content = BytesIO(('{"id":"' + self.id + '","after":0,"after":1}').encode())
        await self.failure(400, CallResource(self.relay, "poll")._async_render_POST(req))
        for body, code in [(b"{" + b"0" * 2000, 413), (b"{}", 400), (b"[", 400)]:
            req.content = BytesIO(body)
            await self.failure(code, CallResource(self.relay, "poll")._async_render_POST(req))
        self.assertTrue(canonical(self.id, 22, 16, 16))
        self.assertFalse(canonical("A" * 21 + "B", 22, 16, 16))
        self.assertFalse(canonical(7, 22, 16, 16))
        await self.post("send", self.b, data=payload())
        values = [payload(MAX_DATA * 3 // 4) for _ in range(3)]
        for value in values:
            await self.post("send", self.a, data=value)
        await self.post("send", self.a, data=values[0])
        await self.failure(429, self.post("send", self.a, data=payload()))
        page = await self.post("poll", self.b, after=0)
        self.assertEqual([e["seq"] for e in page["events"]], [1, 2])
        self.assertLess(len(json.dumps(page)), 256 * 1024)
        self.assertEqual((await self.post("poll", self.b, after=2))["events"], [{"seq": 3, "data": values[2]}])

    async def test_expiry_rate_limit_and_restart(self):
        await self.create()
        self.now += 100
        await self.failure(404, self.post("poll", self.a, after=0))
        self.assertEqual(self.relay.calls, {})
        await self.create()
        self.api._auth = SimpleNamespace(get_access_token_from_request=lambda req: req.identity,
            get_user_by_access_token=AsyncMock(side_effect=lambda identity: identity))
        self.account_validity = SimpleNamespace(is_user_expired=AsyncMock(return_value=False))
        self.api._hs = SimpleNamespace(get_account_validity_handler=lambda: self.account_validity)
        self.api._store.get_user_locked_status = AsyncMock(return_value=False)
        self.relay = CallRelay(self.api, now=lambda: self.now)
        await self.failure(404, self.post("poll", self.a, after=0))
        self.relay.starts.per_address = 1
        await self.create()
        self.id = payload(16)
        await self.failure(429, self.create())

    async def test_overlap_and_membership_change_during_poll(self):
        await self.create()
        entered, unblock = asyncio.Event(), asyncio.Event()

        async def sleep(_):
            entered.set()
            await unblock.wait()
        self.api.sleep = sleep
        first = asyncio.create_task(self.post("poll", self.a, after=0))
        await entered.wait()
        await self.failure(429, self.post("poll", self.a, after=0))
        self.members[self.c] = "invite"
        unblock.set()
        await self.failure(403, first)
        self.assertFalse(self.relay.waiting)

    async def test_token_revoked_during_poll_discards_result(self):
        await self.create()
        async def revoke(_):
            self.api._auth.get_user_by_access_token.side_effect = SynapseError(401, "Expired", "M_UNKNOWN_TOKEN")
        self.api.sleep = revoke
        await self.failure(401, self.post("poll", self.a, after=0))
        self.assertFalse(self.relay.waiting)

    async def test_account_locked_or_expired_during_wait(self):
        await self.create()
        for check in (self.api._store.get_user_locked_status, self.account_validity.is_user_expired):
            check.return_value = True
            await self.failure(403, self.post("poll", self.a, after=0))
            check.return_value = False
            self.assertFalse(self.relay.waiting)

    async def test_global_and_per_person_limits_and_ended_expiry(self):
        for _ in range(3):
            self.id = payload(16)
            await self.create()
        self.id = payload(16)
        await self.failure(429, self.create())
        self.id = next(iter(self.relay.calls))
        await self.post("end", self.a)
        await self.failure(403, self.post("send", self.a, data=payload()))
        self.now += 101
        self.relay.prune()
        self.assertFalse(self.relay.calls)
