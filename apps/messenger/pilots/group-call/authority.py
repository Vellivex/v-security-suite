"""Unregistered three-seat call authority for the isolated pilot. No HTTP route or database."""
import base64
import collections
import dataclasses
import secrets
import time


def check(test):
    if not test:
        raise ValueError("Group call unavailable")


def canonical(value, size):
    if not isinstance(value, str) or len(value) != (8 * size + 5) // 6:
        return False
    try:
        raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except ValueError:
        return False
    return len(raw) == size and base64.urlsafe_b64encode(raw).decode().rstrip("=") == value


@dataclasses.dataclass(repr=False)
class Session:
    id: str
    room: str
    accounts: tuple
    creator: tuple
    epoch: str
    created: float
    members: tuple = ()
    accepted: dict = dataclasses.field(default_factory=dict)
    inbox: dict = dataclasses.field(default_factory=dict)
    touched: dict = dataclasses.field(default_factory=dict)


class GroupCallAuthority:
    """Identity arguments must come from an authenticated Matrix access token, never a JSON user field."""
    def __init__(self, read_members, local_user, now=time.monotonic):
        self.read_members = read_members
        self.local_user = local_user
        self.now = now
        self.sessions = {}

    def prune(self):
        now = self.now()
        for key, session in list(self.sessions.items()):
            if (now - session.created >= 3600 or
                (len(session.accepted) != 3 and now - session.created >= 90) or
                (len(session.accepted) == 3 and any(now - seen >= 8 for seen in session.touched.values()))):
                self.sessions.pop(key)

    def invalidate(self, room):
        for key, session in list(self.sessions.items()):
            if session.room == room:
                self.sessions.pop(key)

    async def on_new_event(self, event, _state_events):
        if event.type in {"m.room.member", "m.room.encryption", "m.room.join_rules", "m.room.create", "m.room.tombstone"}:
            self.invalidate(event.room_id)

    async def _members(self, session):
        try:
            snapshot = tuple(sorted(await self.read_members(session.room, session.accounts)))
        except Exception:
            self.invalidate(session.room)
            raise
        self.prune()
        check(self.sessions.get(session.id) is session)
        if tuple(user for user, _event in snapshot) != session.accounts or (session.members and session.members != snapshot):
            self.invalidate(session.room)
            check(False)
        return snapshot

    async def create(self, id, room, users, identity):
        self.prune()
        check(canonical(id, 16) and id not in self.sessions and len(self.sessions) < 24 and
              isinstance(room, str) and room.startswith("!") and 1 < len(room) <= 255 and len(users) == 3 and
              len(set(users)) == 3 and all(self.local_user(u) for u in users) and identity[0] in users and
              isinstance(identity[1], str) and 0 < len(identity[1]) <= 128)
        check(not any(set(s.accounts).intersection(users) for s in self.sessions.values()))
        session = Session(id,room,tuple(sorted(users)),identity,secrets.token_urlsafe(18),self.now())
        self.sessions[id] = session  # A membership event while the state read awaits must invalidate this reservation.
        try:
            session.members = await self._members(session)
            return self.binding(session)
        except BaseException:
            if self.sessions.get(id) is session:
                self.sessions.pop(id)
            raise

    @staticmethod
    def binding(session):
        return [session.room, session.epoch, [list(item) for item in session.members]]

    async def _lookup(self, id, identity):
        self.prune()
        session = self.sessions.get(id)
        check(session and identity[0] in session.accounts and identity[1] and len(identity[1]) <= 128)
        if identity[0] == session.creator[0]:
            check(identity == session.creator)
        if identity[0] in session.accepted:
            check(session.accepted[identity[0]][0] == identity[1])
        await self._members(session)
        # Another concurrent accept may have bound a different device across the state read.
        if identity[0] in session.accepted:
            check(session.accepted[identity[0]][0] == identity[1])
        return session

    async def accept(self, id, identity, public_key):
        check(canonical(public_key, 65) and base64.urlsafe_b64decode(public_key+"=")[0] == 4)
        session = await self._lookup(id,identity)
        user, device = identity
        current = session.accepted.get(user)
        check(current is None or current == (device,public_key))
        check(all(bound_key != public_key or account == user for account, (_,bound_key) in session.accepted.items()))
        session.accepted[user] = (device,public_key)
        session.touched[user] = self.now()
        if len(session.accepted) == 3 and not session.inbox:
            session.inbox = {u: collections.defaultdict(list) for u in session.accounts}
            session.touched = dict.fromkeys(session.accounts,self.now())

    async def lease(self, id, identity):
        session = await self._lookup(id,identity)
        check(identity[0] in session.accepted)
        session.touched[identity[0]] = self.now()
        return {"binding":self.binding(session),"devices":[[u,*session.accepted[u]]
                for u in sorted(session.accepted)]}

    async def send(self, id, identity, recipient, data):
        session = await self._lookup(id,identity)
        check(len(session.accepted)==3 and recipient in session.accounts and recipient!=identity[0] and
              isinstance(data,bytes) and 29 <= len(data) <= 72_000)
        session.touched[identity[0]] = self.now()
        queue = session.inbox[recipient][identity[0]]
        if data not in queue:
            check(len(queue) < 3)
            queue.append(data)

    async def poll(self, id, identity, sender, after):
        session = await self._lookup(id,identity)
        check(len(session.accepted)==3 and sender in session.accounts and sender!=identity[0])
        session.touched[identity[0]] = self.now()
        queue = session.inbox[identity[0]][sender]
        check(type(after) is int and 0<=after<=len(queue))
        return tuple(enumerate(queue[after:after+2],after+1))

    async def end(self, id, identity):
        session = await self._lookup(id,identity)
        self.sessions.pop(session.id)


def synapse_members_reader(api):
    """Use encrypted invite-only room state at the same snapshot and a bounded summary check."""
    async def read(room, users):
        encryption, rules, create = ("m.room.encryption",""), ("m.room.join_rules",""), ("m.room.create","")
        keys = [("m.room.member",u) for u in users]
        state = await api.get_room_state(room,[encryption,rules,create,("m.room.tombstone",""),*keys])
        check(encryption in state and state[encryption].content.get("algorithm")=="m.megolm.v1.aes-sha2" and
              rules in state and state[rules].content.get("join_rule")=="invite" and create in state and
              state[create].content.get("type") is None and ("m.room.tombstone","") not in state and
              all(key in state and state[key].content.get("membership")=="join" for key in keys))
        summary=await api._store.get_room_summary(room)
        joined,invited=summary.get("join"),summary.get("invite")
        check(joined and joined.count==3 and not (invited and invited.count) and
              {u for u,_ in joined.members}==set(users))
        return [(key[1],state[key].event_id) for key in keys]
    return read
