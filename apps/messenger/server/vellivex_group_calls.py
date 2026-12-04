# SPDX-License-Identifier: GPL-3.0-or-later
"""Opt-in, bounded, single-process signalling for private three-person Matrix rooms."""
import base64
from dataclasses import dataclass, field
import hashlib
import json
import re
import secrets
import time

from cryptography.hazmat.primitives.asymmetric import ec
from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource
from synapse.types import UserID

from vellivex_calls import LOCALPART, canonical, unique_fields
from vellivex_email_auth import admit
from vellivex_email_state import AddressBudget, RateLimited

BASE = "/_synapse/client/vellivex/group-call/v1/"
FIELDS = {"capabilities": set(), "create": {"id", "room", "users"}, "accept": {"id", "key"}, "lease": {"id"},
          "send": {"id", "to", "data"}, "poll": {"id", "from", "after"}, "end": {"id"}}
STATE = ("m.room.member", "m.room.encryption", "m.room.join_rules", "m.room.create", "m.room.tombstone")
MAX_CALLS, MAX_SIGNALS, MAX_DATA = 6, 3, 128 * 1024
RING_SECONDS, LEASE_SECONDS, MAX_SECONDS = 90, 8, 3600


def denied():
    return SynapseError(403, "Group call access denied.", Codes.FORBIDDEN)


def missing():
    return SynapseError(404, "Group call unavailable.", Codes.NOT_FOUND)


def invalid():
    return SynapseError(400, "Invalid group call request.", Codes.INVALID_PARAM)


def busy():
    return SynapseError(409, "Group call or seat is already in use.")


def limited():
    return SynapseError(429, "Group call capacity reached.", Codes.LIMIT_EXCEEDED)


def unpack(request, operation):
    if request.args or (request.getHeader("Content-Type") or "").partition(";")[0].strip().lower() != "application/json":
        raise invalid()
    limit = MAX_DATA + 512 if operation == "send" else 4096 if operation == "lease" else 2048
    raw = request.content.read(limit + 1)
    if len(raw) > limit:
        raise SynapseError(413, "Group call request too large.", Codes.TOO_LARGE)
    try:
        body = json.loads(raw.decode(), object_pairs_hook=unique_fields)
    except (UnicodeError, ValueError, RecursionError):
        raise invalid() from None
    if type(body) is not dict:
        raise invalid()
    probe = operation == "lease" and set(body) == {"id", "status", "binding", "caller"} and body.get("status") is True
    bound_end = operation == "end" and set(body) == {"id", "epoch"} and canonical(body.get("epoch"), 24, 18, 18)
    if probe and (not isinstance(body["caller"], str) or not isinstance(body["binding"], list)):
        raise invalid()
    if not probe and not bound_end and set(body) != FIELDS[operation]:
        raise invalid()
    if operation != "capabilities" and not canonical(body["id"], 22, 16, 16):
        raise invalid()
    if operation == "send" and not canonical(body["data"], MAX_DATA, 29, MAX_DATA * 3 // 4):
        raise invalid()
    if operation == "poll" and (type(body["after"]) is not int or not 0 <= body["after"] <= MAX_SIGNALS):
        raise invalid()
    if operation == "accept":
        key = body["key"]
        if not canonical(key, 87, 65, 65):
            raise invalid()
        point = base64.urlsafe_b64decode(key + "=")
        if point[0] != 4:
            raise invalid()
        try:
            ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
        except ValueError:
            raise invalid() from None
    return body


@dataclass(frozen=True, repr=False)
class Participant:
    user: str
    device: str
    token_id: int
    device_key: bytes


@dataclass(repr=False)
class Session:
    room: str
    users: tuple
    creator: Participant
    started: float
    epoch: str = field(default_factory=lambda: secrets.token_urlsafe(18))
    generation: int = -1
    members: tuple = ()
    seats: dict = field(default_factory=dict)
    touched: dict = field(default_factory=dict)
    inbox: dict = field(default_factory=dict)

    def expired(self, now):
        if now - self.started >= MAX_SECONDS:
            return True
        if len(self.seats) != 3:
            return now - self.started >= RING_SECONDS
        return any(now - seen >= LEASE_SECONDS for seen in self.touched.values())

    def permits(self, actor):
        if actor.user not in self.users or (actor.user == self.creator.user and actor != self.creator):
            raise denied()
        seat = self.seats.get(actor.user)
        if seat and seat[0] != actor:
            raise denied()

    def binding(self):
        return [self.room, self.epoch, [list(member) for member in self.members]]


class RoomAuthority:
    """Use native room generations to catch a participant who briefly joined or left between requests."""
    def __init__(self, api):
        self.api = api

    async def generation(self, room):
        def select(txn):
            txn.execute("SELECT MAX(stream_id) FROM current_state_delta_stream WHERE room_id=?", (room,))
            return txn.fetchone()[0]
        return await self.api.run_db_interaction("vellivex_group_generation", select)

    @staticmethod
    def device_key(txn, user, device, token_id):
        # Only a numeric token ID is retained. Synapse owns token validity, device keys and account status.
        txn.execute("SELECT k.key_json FROM access_tokens t JOIN devices d ON d.user_id=t.user_id "
                    "AND d.device_id=t.device_id JOIN users u ON u.name=t.user_id JOIN e2e_device_keys_json k ON "
                    "k.user_id=d.user_id AND k.device_id=d.device_id WHERE t.id=? AND t.user_id=? AND "
                    "t.device_id=? AND t.puppets_user_id IS NULL AND (t.valid_until_ms IS NULL OR t.valid_until_ms>?) "
                    "AND d.hidden IS NOT TRUE AND u.deactivated=0 AND u.is_guest=0 AND u.admin=0 "
                    "AND u.locked IS NOT TRUE AND u.suspended IS NOT TRUE AND u.appservice_id IS NULL "
                    "AND u.user_type IS NULL AND length(k.key_json)<=8192", (token_id, user, device, int(time.time()*1000)))
        row = txn.fetchone()
        if row is None:
            return None
        record = json.loads(row[0])
        keys = record.get("keys", {})
        if (record.get("user_id") != user or record.get("device_id") != device or not isinstance(keys, dict)
                or not all(isinstance(keys.get(name + ":" + device), str) for name in ("curve25519", "ed25519"))):
            return None
        return hashlib.sha256(row[0].encode()).digest()

    async def participant(self, user, device, token_id):
        key = await self.api.run_db_interaction("vellivex_group_device", self.device_key, user, device, token_id)
        if key is None:
            raise denied()
        return Participant(user, device, token_id, key)

    async def unchanged(self, session):
        actors = {session.creator, *(row[0] for row in session.seats.values())}

        def select(txn):
            txn.execute("SELECT 1 FROM current_state_delta_stream WHERE room_id=? AND stream_id>? "
                        "AND type IN (?,?,?,?,?) LIMIT 1", (session.room, session.generation, *STATE))
            if txn.fetchone():
                return False
            return all(self.device_key(txn, a.user, a.device, a.token_id) == a.device_key for a in actors)
        return await self.api.run_db_interaction("vellivex_group_revocations", select)

    async def roster(self, session):
        members = [("m.room.member", u) for u in session.users]
        encryption, rules, create, tombstone = ((t, "") for t in STATE[1:])
        state = await self.api.get_room_state(session.room, [*members, encryption, rules, create, tombstone])
        if (encryption not in state or state[encryption].content.get("algorithm") != "m.megolm.v1.aes-sha2"
                or rules not in state or state[rules].content.get("join_rule") != "invite"
                or create not in state or state[create].content.get("type") is not None or tombstone in state
                or any(k not in state or state[k].content.get("membership") != "join" for k in members)):
            raise denied()
        summary = await self.api._store.get_room_summary(session.room)
        joined = summary.get("join")
        if (not joined or joined.count != 3 or {u for u, _ in joined.members} != set(session.users)
                or any(summary[k].count for k in ("invite", "knock") if k in summary)):
            raise denied()
        return tuple((key[1], state[key].event_id) for key in members)


class GroupCallRelay:
    def __init__(self, config, api, now=time.monotonic):
        self.api, self.now = api, now
        self.rooms = RoomAuthority(api)
        self.sessions = {}
        self.conference = None
        if "conference" in config:
            from vellivex_conference import ConferenceAuthority
            self.conference = ConferenceAuthority(self, config["conference"])
        self.ip = AddressBudget(per_address=720, total=3600, now=now)
        self.users = AddressBudget(per_address=180, total=2700, now=now)
        self.starts = AddressBudget(per_address=5, total=45, now=now)
        for operation in FIELDS:
            api.register_web_resource(BASE + operation, GroupCallResource(self, operation))
        api.looping_background_call(self.prune, 4000, desc="vellivex_expire_group_calls")

    def prune(self):
        now = self.now()
        for key, session in list(self.sessions.items()):
            if session.expired(now):
                del self.sessions[key]

    def local(self, user):
        if not isinstance(user, str) or len(user) > 255 or not UserID.is_valid(user):
            return False
        parsed = UserID.from_string(user)
        return bool(LOCALPART.fullmatch(parsed.localpart) and self.api.is_mine(parsed))

    async def authenticated(self, request):
        actor = await self.api.get_user_by_req(request)
        user = actor.user.to_string()
        if (not self.local(user) or not isinstance(actor.device_id, str) or not 1 <= len(actor.device_id) <= 128
                or not actor.access_token_id or actor.is_guest or actor.app_service_id or actor.authenticated_entity != user):
            raise denied()
        return await self.rooms.participant(user, actor.device_id, actor.access_token_id)

    def current(self, key, session):
        self.prune()
        if self.sessions.get(key) is not session:
            raise missing()

    async def create(self, key, room, users, actor):
        if (not isinstance(room, str) or not re.fullmatch(r"![!-~]{1,254}", room) or type(users) is not list
                or len(users) != 3 or not all(self.local(u) for u in users) or len(set(users)) != 3):
            raise invalid()
        if actor.user not in users:
            raise denied()
        users = tuple(sorted(users))
        self.prune()
        if key in self.sessions or any(set(users).intersection(s.users) for s in self.sessions.values()):
            raise busy()
        if len(self.sessions) >= MAX_CALLS:
            raise limited()
        session = Session(room, users, actor, self.now())
        self.sessions[key] = session
        try:
            session.generation = await self.rooms.generation(room)
            if session.generation is None:
                raise denied()
            members = await self.rooms.roster(session)
            if not await self.rooms.unchanged(session):
                raise denied()
            self.current(key, session)
            session.members = members
            return {"binding": session.binding()}
        except BaseException:
            if self.sessions.get(key) is session:
                del self.sessions[key]
            raise

    async def lookup(self, key, actor):
        self.prune()
        session = self.sessions.get(key)
        if session is None or not session.members:
            raise missing()
        session.permits(actor)
        try:
            allowed = await self.rooms.unchanged(session)
        except Exception:
            allowed = False
        self.current(key, session)
        if not allowed:
            del self.sessions[key]
            raise denied()
        session.permits(actor)
        return session

    async def operate(self, operation, data, actor):
        if operation == "capabilities":
            result = {"version": 1, "maxMembers": 3, "inviteStatus": True}
            if self.conference is not None:
                result["conference"] = self.conference.capabilities()
            return result
        key = data["id"]
        if operation == "create":
            return await self.create(key, data["room"], data["users"], actor)
        session = await self.lookup(key, actor)
        user = actor.user
        if operation == "lease" and data.get("status") is True:
            # This read grants no seat and refreshes no timers. An unseated member learns
            # only whether the exact invitation already in their possession is still open.
            return {"ringing": (user not in session.seats and len(session.seats) < 3
                                and data["binding"] == session.binding() and data["caller"] == session.creator.user)}
        if operation == "end":
            if "epoch" in data and data["epoch"] != session.epoch:
                raise missing()
            del self.sessions[key]
            return {}
        if operation == "accept":
            seat = (actor, data["key"])
            if ((user in session.seats and session.seats[user] != seat)
                    or any(other[1] == seat[1] for u, other in session.seats.items() if u != user)):
                raise busy()
            was_full = len(session.seats) == 3
            session.seats[user] = seat
            session.touched[user] = self.now()
            if not was_full and len(session.seats) == 3:
                session.touched = dict.fromkeys(session.users, self.now())
            return {}
        if user not in session.seats:
            raise denied()
        if operation == "lease":
            session.touched[user] = self.now()
            return {"binding": session.binding(), "devices": [[u, session.seats[u][0].device, session.seats[u][1]]
                                                               for u in sorted(session.seats)]}
        peer = data["to" if operation == "send" else "from"]
        if len(session.seats) != 3 or peer not in session.users or peer == user:
            raise denied()
        if operation == "send":
            queue = session.inbox.setdefault((user, peer), [])
            if data["data"] not in queue:
                if len(queue) >= MAX_SIGNALS:
                    raise limited()
                queue.append(data["data"])
            session.touched[user] = self.now()
            return {}
        queue = session.inbox.get((peer, user), ())
        after = data["after"]
        if after > len(queue):
            raise invalid()
        session.touched[user] = self.now()
        return {"events": [{"seq": after + 1, "data": queue[after]}] if after < len(queue) else []}


class GroupCallResource(DirectServeJsonResource):
    def __init__(self, relay, operation):
        super().__init__()
        self.relay, self.operation = relay, operation

    async def _async_render_POST(self, request):
        request.setHeader(b"Cache-Control", b"no-store")
        admit(request, self.relay.ip)
        actor = await self.relay.authenticated(request)
        try:
            self.relay.users.admit(actor.user)
            if self.operation == "create":
                self.relay.starts.admit(actor.user)
        except RateLimited:
            raise limited() from None
        return 200, await self.relay.operate(self.operation, unpack(request, self.operation), actor)
