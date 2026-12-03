# SPDX-License-Identifier: GPL-3.0-or-later
import asyncio
from io import BytesIO
import json
import secrets
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

from synapse.api.errors import SynapseError
from vellivex_group_calls import (BASE, FIELDS, GroupCallRelay, GroupCallResource, LEASE_SECONDS, MAX_CALLS, MAX_DATA,
                                  MAX_SECONDS, Participant, RING_SECONDS, RoomAuthority, unpack)


class GroupCallControls(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.clock = 100.0
        self.api = Mock()
        self.api.is_mine.side_effect = lambda uid: uid.domain == "local.test"
        self.relay = GroupCallRelay({}, self.api, now=lambda: self.clock)
        self.rooms = self.relay.rooms = AsyncMock()
        self.rooms.generation.return_value = 1
        self.rooms.unchanged.return_value = True
        self.rooms.roster.side_effect = lambda call: tuple((u, "$generation" + str(i)) for i,u in enumerate(call.users))
        self.people = [self.person(i) for i in range(3)]
        self.id = secrets.token_urlsafe(16)
        self.room = "!three:local.test"

    @staticmethod
    def person(n):
        return Participant("@vx_"+f"{n:032x}"+":local.test", "device", n+1, bytes([n]))

    async def result(self, status, awaitable):
        with self.assertRaises(SynapseError) as raised:
            await awaitable
        self.assertEqual(status, raised.exception.code)

    async def send(self, operation, actor=None, **values):
        return await self.relay.operate(operation, {"id":self.id,**values}, actor or self.people[0])

    async def create(self):
        return await self.send("create", room=self.room, users=[p.user for p in self.people])

    async def accept_all(self):
        for i,p in enumerate(self.people):
            await self.send("accept", p, key="fixture-key-"+str(i))

    async def test_opt_in_room_and_unchangeable_seat(self):
        self.assertEqual({arg.args[0] for arg in self.api.register_web_resource.call_args_list}, {BASE+op for op in FIELDS})
        created = await self.create()
        self.assertEqual(created["binding"][0],self.room)
        await self.result(409,self.create())
        await self.result(403,self.send("lease",self.people[1]))
        await self.result(403,self.send("lease",self.person(9)))
        await self.send("accept",self.people[0],key="key-0")
        await self.result(409,self.send("accept",self.people[1],key="key-0"))
        await self.send("accept",self.people[1],key="key-1")
        alternate = Participant(self.people[1].user,"second",101,b"other")
        await self.result(403,self.send("lease",alternate))
        await self.result(409,self.send("accept",self.people[1],key="different"))
        await self.result(403,self.send("send",to=self.people[1].user,data="not yet"))

    async def test_invitation_probe_is_exact_private_and_grants_no_seat(self):
        binding = (await self.create())["binding"]
        alice, bob, _ = self.people
        probe = {"status": True, "binding": binding, "caller": alice.user}
        before = dict(self.relay.sessions[self.id].touched)
        self.assertEqual(await self.send("lease", bob, **probe), {"ringing": True})
        self.assertEqual(await self.send("lease", bob, **{**probe, "caller": bob.user}), {"ringing": False})
        self.assertEqual(await self.send("lease", bob, **{**probe, "binding": [self.room, "other", binding[2]]}), {"ringing": False})
        self.assertEqual(self.relay.sessions[self.id].touched, before)
        self.assertEqual(self.relay.sessions[self.id].seats, {})
        await self.result(403, self.send("lease", self.person(9), **probe))
        await self.result(403, self.send("lease", bob))
        await self.result(404, self.send("end", bob, epoch=secrets.token_urlsafe(18)))
        self.assertEqual(await self.send("lease", bob, **probe), {"ringing": True})
        await self.send("accept", bob, key="fixture")
        self.assertEqual(await self.send("lease", bob, **probe), {"ringing": False})
        await self.send("end", bob, epoch=binding[1])
        await self.result(404, self.send("lease", bob, **probe))

    async def test_immutable_separate_queues_and_bounded_single_event_response(self):
        await self.create()
        await self.accept_all()
        alice,bob,carol=self.people
        payload = "q" * (MAX_DATA - 1)
        for i in range(3):
            await self.send("send",alice,to=bob.user,data=payload+str(i))
            await self.send("send",alice,to=bob.user,data=payload+str(i))
        await self.result(429,self.send("send",alice,to=bob.user,data="fourth"))
        for i in range(3):
            page=await self.send("poll",bob,**{"from":alice.user,"after":i})
            self.assertEqual(page,{"events":[{"seq":i+1,"data":payload+str(i)}]})
            self.assertLess(len(json.dumps(page)),MAX_DATA+100)
            self.assertEqual(page,await self.send("poll",bob,**{"from":alice.user,"after":i}))
        self.assertEqual(await self.send("poll",carol,**{"from":alice.user,"after":0}),{"events":[]})
        await self.result(400,self.send("poll",carol,**{"from":alice.user,"after":1}))
        await self.send("end",bob)
        self.assertFalse(self.relay.sessions)
        await self.result(404,self.send("lease",carol))

    async def test_deadlines_busy_races_and_capacity(self):
        await self.create()
        self.clock += RING_SECONDS
        await self.result(404,self.send("lease"))
        await self.create()
        await self.accept_all()
        for i in range(1,9):
            self.clock+=1
            if i<LEASE_SECONDS:
                await self.send("lease")
        await self.result(404,self.send("lease"))
        for group in range(MAX_CALLS):
            self.people=[self.person(3*group+i) for i in range(3)]
            self.id=secrets.token_urlsafe(16)
            await self.create()
        self.people=[self.person(70+i) for i in range(3)]
        self.id=secrets.token_urlsafe(16)
        await self.result(429,self.create())
        self.clock+=MAX_SECONDS
        await self.create()
        self.assertEqual(len(self.relay.sessions),1)

    async def test_no_stale_result_after_reservation_expiry_or_concurrent_accept(self):
        started, release=asyncio.Event(),asyncio.Event()
        async def pause(_):
            started.set()
            await release.wait()
            return True
        await self.create()
        self.rooms.unchanged.side_effect=pause
        bob=self.people[1]
        alternate=Participant(bob.user,"other",12,b"other")
        a=asyncio.create_task(self.send("accept",bob,key="first"))
        await started.wait()
        b=asyncio.create_task(self.send("accept",alternate,key="second"))
        await asyncio.sleep(0)
        release.set()
        answers=await asyncio.gather(a,b,return_exceptions=True)
        self.assertEqual(sum(x=={} for x in answers),1)
        self.assertEqual([x.code for x in answers if isinstance(x,SynapseError)],[403])
        started.clear();release.clear()
        outstanding=asyncio.create_task(self.send("end"))
        await started.wait()
        self.clock+=RING_SECONDS
        self.relay.prune()
        self.rooms.unchanged.side_effect=None
        await self.create()
        release.set()
        await self.result(404,outstanding)
        self.assertIn(self.id,self.relay.sessions)

    async def test_state_read_failure_denies_and_discards_ciphertext(self):
        await self.create()
        await self.accept_all()
        await self.send("send",to=self.people[1].user,data="opaque")
        self.rooms.unchanged.side_effect=RuntimeError("state unavailable")
        await self.result(403,self.send("poll",self.people[1],**{"from":self.people[0].user,"after":0}))
        self.assertEqual({},self.relay.sessions)

    async def test_room_state_rejects_public_plaintext_space_tombstones_and_pending_invites(self):
        room = SimpleNamespace(room=self.room, users=[p.user for p in self.people])
        events = {("m.room.encryption",""): {"algorithm":"m.megolm.v1.aes-sha2"},
                  ("m.room.create",""): {}, ("m.room.join_rules",""): {"join_rule":"invite"}}
        events.update({("m.room.member", user): {"membership":"join"} for user in room.users})
        summary = {"join": SimpleNamespace(count=3, members=[(user,"$event") for user in room.users])}
        self.api._store.get_room_summary = AsyncMock(return_value=summary)
        def set_events(items):
            self.api.get_room_state = AsyncMock(return_value={key: SimpleNamespace(content=value,event_id="$event")
                                                               for key,value in items.items()})
        authority = RoomAuthority(self.api)
        set_events(events)
        self.assertEqual(len(await authority.roster(room)), 3)
        for key, value in [(("m.room.encryption",""),{}), (("m.room.create",""),{"type":"m.space"}),
                           (("m.room.join_rules",""),{"join_rule":"public"}), (("m.room.tombstone",""),{}),
                           (("m.room.member",room.users[-1]),{"membership":"leave"})]:
            set_events({**events,key:value})
            await self.result(403,authority.roster(room))
        set_events(events)
        summary["invite"] = SimpleNamespace(count=1)
        await self.result(403,authority.roster(room))

    async def test_strict_wire_and_rate_budgets(self):
        def req(value):
            request=Mock()
            request.args={}
            request.getHeader.return_value="application/json"
            request.content=BytesIO(value)
            request.getClientAddress.return_value=SimpleNamespace(host="127.0.0.1")
            return request
        for operation, raw, code in [
            ("lease",b'{"id":"bad"}',400),("capabilities",b'{"user":"spoof"}',400),
            ("end",b'{"id":"bad","id":"also bad"}',400),("send",b"x"*(MAX_DATA+513),413),
            ("accept",json.dumps({"id":self.id,"key":"B"+"A"*86}).encode(),400),
            ("poll",json.dumps({"id":self.id,"from":"peer","after":True}).encode(),400),
            ("send",json.dumps({"id":self.id,"to":"peer","data":"not_padded="}).encode(),400)]:
            with self.assertRaises(SynapseError) as err:
                unpack(req(raw),operation)
            self.assertEqual(err.exception.code,code)
        self.relay.authenticated=AsyncMock(return_value=self.people[0])
        self.relay.users.per_address=1
        handler=GroupCallResource(self.relay,"capabilities")
        self.assertEqual((await handler._async_render_POST(req(b'{}')))[0],200)
        await self.result(429,handler._async_render_POST(req(b'{}')))
