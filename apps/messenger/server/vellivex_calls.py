# SPDX-License-Identifier: GPL-3.0-or-later
"""Bounded, in-memory opaque call signalling for the single-process Messenger homeserver."""
import base64
import json
import re
import time
from dataclasses import dataclass, field

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource
from synapse.types import UserID

from vellivex_email_auth import admit
from vellivex_email_state import AddressBudget, RateLimited

BASE = "/_synapse/client/vellivex/call/"
FIELDS = {"create": {"id", "room", "peer"}, "send": {"id", "data"}, "poll": {"id", "after"}, "end": {"id"}}
MAX_DATA = 96 * 1024
MAX_SIGNALS = 3
MAX_CALLS = 48
MAX_PER_USER = 3
MAX_POLLS = 64
RING_SECONDS = 100
IDLE_SECONDS = 120
MAX_SECONDS = 2 * 60 * 60
END_SECONDS = 100
LOCALPART = re.compile(r"vx_[0-9a-f]{32}\Z")
B64 = re.compile(r"[A-Za-z0-9_-]+\Z")


def bad():
    return SynapseError(400, "Invalid call request.", Codes.INVALID_PARAM)


def denied():
    return SynapseError(403, "Call access denied.", Codes.FORBIDDEN)


def limited():
    return SynapseError(429, "Call capacity reached. Try again later.", Codes.LIMIT_EXCEEDED)


def canonical(value, maximum, minimum_bytes, maximum_bytes):
    if not isinstance(value, str) or not 1 <= len(value) <= maximum or not B64.fullmatch(value):
        return False
    try:
        raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except ValueError:
        return False
    return minimum_bytes <= len(raw) <= maximum_bytes and base64.urlsafe_b64encode(raw).rstrip(b"=").decode() == value


def unique_fields(pairs):
    value = dict(pairs)
    if len(value) != len(pairs):
        raise ValueError("Duplicate field")
    return value


def parse(request, operation):
    content_type = (request.getHeader("Content-Type") or "").partition(";")[0].strip().lower()
    if request.args or content_type != "application/json":
        raise bad()
    maximum = MAX_DATA + 256 if operation == "send" else 1536
    data = request.content.read(maximum + 1)
    if len(data) > maximum:
        raise SynapseError(413, "Call request too large.", Codes.TOO_LARGE)
    try:
        body = json.loads(data.decode("utf-8"), object_pairs_hook=unique_fields)
    except (ValueError, UnicodeError, RecursionError):
        raise bad() from None
    if type(body) is not dict or set(body) != FIELDS[operation] or not canonical(body["id"], 22, 16, 16):
        raise bad()
    if operation == "send" and not canonical(body["data"], MAX_DATA, 29, MAX_DATA * 3 // 4):
        raise bad()
    if operation == "poll" and (type(body["after"]) is not int or not 0 <= body["after"] <= MAX_SIGNALS):
        raise bad()
    return body


@dataclass
class Call:
    caller: str
    device: str
    callee: str
    room: str
    created: float
    touched: float
    answering: str | None = None
    ended: float | None = None
    # Index zero is the caller's inbox. Sequence numbers index the immutable per-recipient queue.
    inbox: tuple[list[str], list[str]] = field(default_factory=lambda: ([], []), repr=False)

    def expired(self, now):
        if self.ended is not None:
            return now - self.ended >= END_SECONDS
        return (now - self.created >= MAX_SECONDS or now - self.touched >= IDLE_SECONDS
                or (self.answering is None and now - self.created >= RING_SECONDS))

    def side(self, user, device):
        if user == self.caller and device == self.device:
            return 0
        if user == self.callee and (self.answering is None or self.answering == device):
            return 1
        raise denied()

    def end(self, now):
        if self.ended is None:
            self.ended = now
            for queue in self.inbox:
                queue.clear()


class CallRelay:
    def __init__(self, api, now=time.monotonic):
        self.api = api
        self.now = now
        self.calls = {}
        self.waiting = set()
        self.requests = AddressBudget(per_address=480, total=4800, now=now)
        self.users = AddressBudget(per_address=150, total=3600, now=now)
        self.starts = AddressBudget(per_address=10, total=180, now=now)
        for op in FIELDS:
            api.register_web_resource(BASE + op, CallResource(self, op))
        api.looping_background_call(self.prune, 30_000, desc="vellivex_expire_call_signals")

    def prune(self):
        now = self.now()
        for key in [k for k, call in self.calls.items() if call.expired(now)]:
            self.calls.pop(key)

    async def authenticated(self, request):
        return self.identity(await self.api.get_user_by_req(request))

    def identity(self, requester):
        user = requester.user.to_string()
        if (not requester.device_id or not requester.access_token_id or requester.is_guest or requester.app_service_id
                or requester.authenticated_entity != user or not self.api.is_mine(requester.user)
                or not LOCALPART.fullmatch(requester.user.localpart)):
            raise denied()
        return user, requester.device_id

    async def recheck_poll_session(self, request):
        # Pinned Synapse binds the authenticated requester to an HTTP request exactly once.
        # Revalidate the original bearer and account before delivering data after a wait,
        # without trying to register the same request again.
        auth = self.api._auth
        fresh = await auth.get_user_by_access_token(auth.get_access_token_from_request(request))
        user, device = self.identity(fresh)
        if (await self.api._store.get_user_locked_status(user)
                or await self.api._hs.get_account_validity_handler().is_user_expired(user)):
            raise denied()
        return user, device

    async def room_allows(self, room, caller, callee):
        encryption = ("m.room.encryption", "")
        caller_member, callee_member = ("m.room.member", caller), ("m.room.member", callee)
        # These three events share a room-state snapshot. Check the bounded membership summary last
        # so an extra join or invitation during the state lookup also stops disclosure.
        state = await self.api.get_room_state(room, [encryption, caller_member, callee_member])
        if encryption not in state or state[encryption].content.get("algorithm") != "m.megolm.v1.aes-sha2":
            return False
        if any(key not in state or state[key].content.get("membership") != "join" for key in (caller_member, callee_member)):
            return False
        summary = await self.api._store.get_room_summary(room)
        joined, invited = summary.get("join"), summary.get("invite")
        return bool(joined and joined.count == 2 and not (invited and invited.count)
                    and {user for user, _ in joined.members} == {caller, callee})

    def lookup(self, key):
        self.prune()
        call = self.calls.get(key)
        if call is None:
            raise SynapseError(404, "Call unavailable.", Codes.NOT_FOUND)
        return call

    async def create(self, user, device, body):
        peer, room, key = body["peer"], body["room"], body["id"]
        if not isinstance(room, str) or not re.fullmatch(r"![!-~]{1,254}", room) or not isinstance(peer, str) or len(peer) > 255:
            raise bad()
        if not UserID.is_valid(peer):
            raise bad()
        peer_id = UserID.from_string(peer)
        if peer == user or not self.api.is_mine(peer_id) or not LOCALPART.fullmatch(peer_id.localpart):
            raise denied()
        if not await self.room_allows(room, user, peer):
            raise denied()
        self.prune()
        old = self.calls.get(key)
        if old is not None:
            if (old.caller, old.device, old.callee, old.room) == (user, device, peer, room) and old.ended is None:
                return {}
            raise denied()
        if len(self.calls) >= MAX_CALLS or any(sum(p in (c.caller, c.callee) and c.ended is None
                                                     for c in self.calls.values()) >= MAX_PER_USER for p in (user, peer)):
            raise limited()
        now = self.now()
        self.calls[key] = Call(user, device, peer, room, now, now)
        return {}

    async def eligible(self, key, user, device):
        call = self.lookup(key)
        call.side(user, device)
        valid = await self.room_allows(call.room, call.caller, call.callee)
        # Another coroutine may have finished, rebound a device or expired this record while we waited.
        if self.lookup(key) is not call:
            raise denied()
        side = call.side(user, device)
        if not valid:
            call.end(self.now())
            raise denied()
        return call, side

    async def operate(self, request, user, device, op, body):
        key = body["id"]
        call, side = await self.eligible(key, user, device)
        if op == "end":
            if side == 1 and call.answering is None and call.ended is None:
                # Declining is explicit. It closes the invitation without reading any offer.
                call.answering = device
            call.end(self.now())
            return {}
        if op == "send":
            if call.ended is not None:
                raise denied()
            queue = call.inbox[1 - side]
            value = body["data"]
            if value not in queue:
                if len(queue) >= MAX_SIGNALS:
                    raise limited()
                if side == 1 and call.answering is None:
                    call.answering = device
                queue.append(value)
            call.touched = self.now()
            return {}

        if side == 1 and call.answering is None:
            return {"events": [], "ended": call.ended is not None}
        after = body["after"]
        if call.ended is None and after > len(call.inbox[side]):
            raise bad()
        if call.ended is None and after == len(call.inbox[side]):
            slot = (key, side)
            if slot in self.waiting or len(self.waiting) >= MAX_POLLS:
                raise limited()
            self.waiting.add(slot)
            try:
                await self.api.sleep(2)
                # Check both the authenticated device and current room after the bounded long poll.
                if await self.recheck_poll_session(request) != (user, device):
                    raise denied()
                call_again, side = await self.eligible(key, user, device)
                if call_again is not call:
                    raise denied()
            finally:
                self.waiting.discard(slot)
        if call.ended is None:
            call.touched = self.now()
        events = [{"seq": n + 1, "data": value} for n, value in enumerate(call.inbox[side]) if n >= after][:2]
        return {"events": events, "ended": call.ended is not None}


class CallResource(DirectServeJsonResource):
    def __init__(self, relay, operation):
        super().__init__()
        self.relay = relay
        self.operation = operation

    async def _async_render_POST(self, request):
        request.setHeader(b"Cache-Control", b"no-store")
        admit(request, self.relay.requests)
        user, device = await self.relay.authenticated(request)
        try:
            self.relay.users.admit(user)
            if self.operation == "create":
                self.relay.starts.admit(user)
        except RateLimited:
            raise limited() from None
        body = parse(request, self.operation)
        if self.operation == "create":
            return 200, await self.relay.create(user, device, body)
        return 200, await self.relay.operate(request, user, device, self.operation, body)
