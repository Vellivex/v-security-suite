"""Local stdio transport with predetermined test identities. Never run as an HTTP endpoint."""
import asyncio
import json
from pathlib import Path
import sys
from types import SimpleNamespace

sys.path.insert(0,str(Path(__file__).resolve().parents[3]/"apps/messenger/pilots/group-call"))
from authority import GroupCallAuthority

USERS=["@a:fixture.invalid","@b:fixture.invalid","@c:fixture.invalid"]
ROOM="!group:fixture.invalid"
MEMBERS=[(u,"$member"+str(i)) for i,u in enumerate(USERS)]


async def members(room, users):
    if room != ROOM or set(users)!=set(USERS):raise ValueError()
    return MEMBERS


async def main():
    authority=GroupCallAuthority(members,lambda u:u in USERS)
    for line in sys.stdin:
        req=json.loads(line)
        try:
            op,id,slot=req["op"],req["id"],req["slot"]
            if type(slot) is not int or not 0<=slot<3:raise ValueError()
            identity=(USERS[slot],"PHONE"+str(slot))
            if op=="create":reply=await authority.create(id,ROOM,USERS,identity)
            elif op=="accept":reply=await authority.accept(id,identity,req["publicKey"])
            elif op=="lease":reply=await authority.lease(id,identity)
            elif op=="send":
                if req["box"]["from"]!=identity[0] or req["box"]["id"]!=id:raise ValueError()
                data=json.dumps(req["box"],separators=(",",":")).encode()
                reply=await authority.send(id,identity,req["box"]["to"],data)
            elif op=="poll":
                entries=await authority.poll(id,identity,req["sender"],req["after"])
                reply=[[seq,json.loads(data)] for seq,data in entries]
            elif op=="membershipEvent":
                await authority.on_new_event(SimpleNamespace(room_id=ROOM,type="m.room.member"),{})
                reply=None
            else:raise ValueError()
            response={"request":req["request"],"value":reply}
        except (ValueError,KeyError):
            response={"request":req["request"],"denied":True}
        print(json.dumps(response,separators=(",",":")),flush=True)


if __name__=="__main__":
    asyncio.run(main())
