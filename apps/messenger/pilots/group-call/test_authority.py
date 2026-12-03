"""Synthetic group authorization. These tests make no network connections."""
import asyncio
import base64
import secrets
import types
import unittest
from unittest.mock import AsyncMock
from authority import GroupCallAuthority, synapse_members_reader


class GroupAuthorityTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.users = ["@one:fixture", "@two:fixture", "@three:fixture"]
        self.pairs = [(u,str(i)) for i,u in enumerate(self.users)]
        self.timestamp = 100
        self.room = "!group:fixture"
        self.id = secrets.token_urlsafe(16)
        self.members = [(u,"$member"+str(i)) for i,u in enumerate(self.users)]
        self.read = AsyncMock(side_effect=lambda room,users:list(self.members))
        self.authority = GroupCallAuthority(self.read,lambda u:u in self.users,lambda:self.timestamp)
        self.keys = [base64.urlsafe_b64encode(b"\x04"+secrets.token_bytes(64)).decode().rstrip("=") for _ in self.users]

    async def start(self):
        return await self.authority.create(self.id,self.room,self.users,self.pairs[0])

    async def accepts(self):
        for pair,key in zip(self.pairs,self.keys):
            await self.authority.accept(self.id,pair,key)

    async def test_separate_opaque_edge_queues_and_three_distinct_devices(self):
        await self.start()
        await self.authority.accept(self.id,self.pairs[0],self.keys[0])
        data=secrets.token_bytes(56)
        with self.assertRaises(ValueError):
            await self.authority.send(self.id,self.pairs[0],self.users[1],data)
        await self.accepts()
        await self.authority.send(self.id,self.pairs[0],self.users[1],data)
        self.assertEqual(await self.authority.poll(self.id,self.pairs[1],self.users[0],0),((1,data),))
        self.assertEqual(await self.authority.poll(self.id,self.pairs[2],self.users[0],0),())
        for user,device in [("@outsider:fixture","x"),(self.users[1],"OTHER")]:
            with self.assertRaises(ValueError):
                await self.authority.poll(self.id,(user,device),self.users[0],0)
        self.assertEqual(len((await self.authority.lease(self.id,self.pairs[2]))["devices"]),3)

    async def test_changed_or_withdrawn_invitation_cancels_all_edges(self):
        await self.start()
        await self.accepts()
        await self.authority.send(self.id,self.pairs[0],self.users[1],secrets.token_bytes(40))
        # Even though the next snapshot contains the same three users, any membership event kills its epoch.
        await self.authority.on_new_event(types.SimpleNamespace(type="m.room.member",room_id=self.room),{})
        for pair in self.pairs:
            with self.assertRaises(ValueError):
                await self.authority.lease(self.id,pair)
        self.assertFalse(self.authority.sessions)

    async def test_member_event_id_changed_rejects_payload_and_erases_queues(self):
        await self.start()
        await self.accepts()
        self.members[1]=(self.users[1],"$rejoined")
        with self.assertRaises(ValueError):
            await self.authority.send(self.id,self.pairs[0],self.users[1],secrets.token_bytes(40))
        self.assertFalse(self.authority.sessions)

    async def test_failed_state_lookup_or_expired_member_cuts_off_all_seats(self):
        await self.start()
        await self.accepts()
        self.read.side_effect=OSError("offline")
        with self.assertRaises(OSError):
            await self.authority.lease(self.id,self.pairs[0])
        self.assertFalse(self.authority.sessions)
        self.read.side_effect=lambda room,users:self.members
        await self.start()
        await self.accepts()
        self.timestamp+=7
        await self.authority.lease(self.id,self.pairs[0])
        await self.authority.lease(self.id,self.pairs[1])
        self.timestamp+=2
        with self.assertRaises(ValueError):
            await self.authority.lease(self.id,self.pairs[1])
        self.assertFalse(self.authority.sessions)

    async def test_membership_event_racing_initial_read_invalidates_reservation(self):
        began,release=asyncio.Event(),asyncio.Event()
        async def snapshot(_room,_users):
            began.set()
            await release.wait()
            return self.members
        self.read.side_effect=snapshot
        opening=asyncio.create_task(self.start())
        await began.wait()
        await self.authority.on_new_event(types.SimpleNamespace(type="m.room.member",room_id=self.room),{})
        release.set()
        with self.assertRaises(ValueError):
            await opening

    async def test_conflicting_device_and_reused_public_key_refused(self):
        await self.start()
        await self.authority.accept(self.id,self.pairs[1],self.keys[1])
        with self.assertRaises(ValueError):
            await self.authority.accept(self.id,(self.users[1],"other"),self.keys[0])
        with self.assertRaises(ValueError):
            await self.authority.accept(self.id,self.pairs[2],self.keys[1])
        with self.assertRaises(ValueError):
            await self.authority.accept(self.id,(self.users[0],"other"),self.keys[0])
        await self.authority.end(self.id,self.pairs[2])
        self.assertFalse(self.authority.sessions)

    async def test_synapse_adapter_checks_room_type_exact_joined_and_zero_invites(self):
        def state(kind,**values):return types.SimpleNamespace(content=values,event_id=kind)
        rows={("m.room.encryption",""):state("$enc",algorithm="m.megolm.v1.aes-sha2"),
              ("m.room.join_rules",""):state("$policy",join_rule="invite"),("m.room.create",""):state("$create")}
        for u,e in self.members:rows[("m.room.member",u)]=state(e,membership="join")
        summary={"join":types.SimpleNamespace(count=3,members=self.members)}
        api=types.SimpleNamespace(get_room_state=AsyncMock(return_value=rows),
            _store=types.SimpleNamespace(get_room_summary=AsyncMock(return_value=summary)))
        read=synapse_members_reader(api)
        self.assertEqual(await read(self.room,self.users),self.members)
        summary["invite"]=types.SimpleNamespace(count=1)
        with self.assertRaises(ValueError):await read(self.room,self.users)
        del summary["invite"]
        rows[("m.room.join_rules","")].content["join_rule"]="public"
        with self.assertRaises(ValueError):await read(self.room,self.users)

if __name__ == "__main__":
    unittest.main()
