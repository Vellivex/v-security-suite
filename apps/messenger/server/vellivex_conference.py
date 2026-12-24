# SPDX-License-Identifier: GPL-3.0-or-later
"""Opt-in local MatrixRTC admission and lease authority for a dedicated LiveKit server."""
import asyncio
import base64
from contextlib import AsyncExitStack, asynccontextmanager
from dataclasses import dataclass, field
from datetime import timedelta
import hashlib
import json
from pathlib import Path
import re
import secrets
import time
from urllib.parse import urlsplit

from signedjson.key import decode_verify_key_bytes
from signedjson.sign import SignatureVerifyException, verify_signed_json
from synapse.api.errors import Codes, SynapseError
from synapse.handlers.worker_lock import NEW_EVENT_DURING_PURGE_LOCK_NAME
from synapse.module_api import DirectServeJsonResource
from twisted.internet.defer import DeferredLock
from unpaddedbase64 import decode_base64

from vellivex_email_auth import admit, require_fields
from vellivex_email_state import AddressBudget, RateLimited
from vellivex_group_calls import RoomAuthority, busy, denied, invalid, limited

BASE = "/_synapse/client/vellivex/conference/v1/"
PARTICIPANTS = 20
MAX_ROOMS = 6
JOIN_SECONDS = 30
ROOM_PREFIX = "vx-conference-"
SLOTS = ("m.call#ROOM", "m.call#room")
MEMBER_EVENT = "org.matrix.msc3401.call.member"
VOLATILE_PROTOCOL = "matrixrtc-volatile-v1"
PRIVATE_INVITES = "direct-v1"
PRIVATE_LIFETIME_MS = 60 * 60 * 1000
PRIVATE_CLOCK_MS = 60 * 1000
PRIVATE_SLOT = re.compile(r"vpc1\.([1-9][0-9]{12})\.([A-Za-z0-9_-]{43})")


def private_slot_current(slot):
    """A call-only, single-use-random locator from encrypted invitations, never a Matrix room ID."""
    match = PRIVATE_SLOT.fullmatch(slot) if isinstance(slot, str) else None
    if not match:
        return False
    remaining = int(match[1]) - int(time.time() * 1000)
    if not 0 < remaining <= PRIVATE_LIFETIME_MS + PRIVATE_CLOCK_MS:
        return False
    nonce = base64.urlsafe_b64decode(match[2] + "=")
    return len(nonce) == 32 and base64.urlsafe_b64encode(nonce).decode().rstrip("=") == match[2]

# The packaged widget's legacy, sticky and stable conference event families.
# Ordinary reactions, encrypted chat and the authenticated to-device path stay independent.
CONFERENCE_ROOM_EVENTS = frozenset({
    MEMBER_EVENT, "m.call.member", "m.call", "org.matrix.msc3401.call",
    "m.rtc.slot", "m.rtc.member", "org.matrix.msc4143.rtc.slot", "org.matrix.msc4143.rtc.member",
    "org.matrix.msc4354.rtc.member", "m.call.notify", "org.matrix.msc4075.call.notify",
    "m.rtc.notification", "org.matrix.msc4075.rtc.notification", "m.rtc.decline",
    "org.matrix.msc4310.rtc.decline", "io.element.call.reaction", "io.element.call.encryption_keys",
    "com.vellivex.conference.gesture.v1", "com.vellivex.conference.challenge.v1",
    "com.vellivex.conference.response.v1", "com.vellivex.conference.media.v2",
    "com.vellivex.conference.challenge.v2", "com.vellivex.conference.response.v2",
    "com.vellivex.call.setup.v1",
})


def identity_for(user, member):
    # MSC4195 identity. This encoding matches Element Call's identity used to look up a peer's frame key.
    raw = json.dumps([user, member], separators=(",", ":"), ensure_ascii=False).encode()
    return base64.b64encode(hashlib.sha256(raw).digest()).decode().rstrip("=")


def origin(value, scheme):
    parsed = urlsplit(value)
    if (parsed.scheme != scheme or not parsed.hostname or parsed.username or parsed.password
            or parsed.path not in ("", "/") or parsed.query or parsed.fragment):
        raise ValueError("Conference endpoints must be fixed secure origins")
    return value.rstrip("/")


class MediaServer:
    def __init__(self, config):
        from livekit import api
        self.api = api
        control = urlsplit(config["control_url"])
        if (control.scheme != "http" or control.hostname not in ("localhost", "127.0.0.1", "::1")
                or control.username or control.password or control.path not in ("", "/") or control.fragment
                or control.query):
            raise ValueError("The dedicated conference control service must use loopback")
        self.url = config["control_url"].rstrip("/")
        self.control_socket = config.get("control_socket")
        if self.control_socket is not None and (self.control_socket != "/run/vellivex-sfu/control.sock"
                                                 or self.url != "http://127.0.0.1:7880"):
            raise ValueError("Use the private conference control socket and loopback origin")
        self.key = Path(config["key_file"]).read_text().strip()
        self.secret = Path(config["secret_file"]).read_text().strip()
        if not self.key or len(self.secret) < 32:
            raise ValueError("Conference API credentials are missing")

    async def _request(self, operation, **fields):
        import aiohttp
        async with AsyncExitStack() as stack:
            timeout = aiohttp.ClientTimeout(total=4)
            session = None
            if self.control_socket:
                # Only the local service can access this mount. No TCP or proxy fallback on failure.
                connector = aiohttp.UnixConnector(path=self.control_socket)
                session = await stack.enter_async_context(aiohttp.ClientSession(
                    connector=connector, timeout=timeout, trust_env=False))
            client = await stack.enter_async_context(self.api.LiveKitAPI(
                self.url, self.key, self.secret, session=session, timeout=timeout, failover=False))
            if operation == "create":
                room = await client.room.create_room(self.api.CreateRoomRequest(
                    name=fields["name"], max_participants=PARTICIPANTS, empty_timeout=60, departure_timeout=10))
                if room.max_participants != PARTICIPANTS or room.name != fields["name"] or not room.sid:
                    raise RuntimeError("Incorrect conference capacity or room identifier")
                return room.sid
            elif operation == "rooms":
                result = await client.room.list_rooms(self.api.ListRoomsRequest())
                return {room.name for room in result.rooms if room.name.startswith(ROOM_PREFIX)}
            elif operation == "roster":
                result = await client.room.list_participants(self.api.ListParticipantsRequest(room=fields["name"]))
                active = {}
                for participant in result.participants:
                    if participant.state != self.api.ParticipantInfo.ACTIVE:
                        continue
                    if not participant.identity or not participant.sid or participant.identity in active:
                        raise RuntimeError("Ambiguous media roster")
                    active[participant.identity] = participant.sid
                return active
            elif operation == "close":
                try:
                    await client.room.delete_room(self.api.DeleteRoomRequest(room=fields["name"]))
                except self.api.TwirpError as err:
                    if err.code != "not_found":
                        raise

    def request(self, operation, **fields):
        return asyncio.run(self._request(operation, **fields))

    def token(self, room, identity):
        grant = self.api.VideoGrants(room_join=True, room=room, can_subscribe=True, can_publish=True,
                                     can_publish_sources=["camera", "microphone"], can_publish_data=False,
                                     can_update_own_metadata=False)
        return (self.api.AccessToken(self.key, self.secret).with_identity(identity).with_grants(grant)
                .with_ttl(timedelta(seconds=JOIN_SECONDS)).to_jwt())


def signing_key(obj, user, kind):
    if obj.get("user_id") != user or obj.get("usage") != [kind] or len(obj["keys"]) != 1:
        raise ValueError("Invalid cross-signing key")
    name, value = next(iter(obj["keys"].items()))
    if name != "ed25519:" + value:
        raise ValueError("Invalid cross-signing key")
    return decode_verify_key_bytes(name, decode_base64(value))


def device_chain(txn, actor):
    """Check the current master -> self signing -> own device chain against Synapse's actual key records."""
    user, device = actor.user, actor.device
    if RoomAuthority.device_key(txn, user, device, actor.token_id) != actor.device_key:
        return None
    try:
        def record(kind):
            txn.execute("SELECT keydata FROM e2e_cross_signing_keys WHERE user_id=? AND keytype=? "
                        "ORDER BY stream_id DESC LIMIT 1", (user, kind))
            row = txn.fetchone()
            return json.loads(row[0]) if row else {}

        def signed(target, target_id, verify_key):
            kid = verify_key.alg + ":" + verify_key.version
            txn.execute("SELECT signature FROM e2e_cross_signing_signatures WHERE user_id=? AND key_id=? "
                        "AND target_user_id=? AND target_device_id=?", (user, kid, user, target_id))
            row = txn.fetchone()
            if row:
                target.setdefault("signatures", {}).setdefault(user, {})[kid] = row[0]
            verify_signed_json(target, user, verify_key)

        master = signing_key(record("master"), user, "master")
        own = record("self_signing")
        signing = signing_key(own, user, "self_signing")
        signed(own, signing.version, master)
        txn.execute("SELECT key_json FROM e2e_device_keys_json WHERE user_id=? AND device_id=?", (user, device))
        target = json.loads(txn.fetchone()[0])
        signed(target, device, signing)
        return (master.version, signing.version)
    except (ValueError, KeyError, TypeError, SignatureVerifyException):
        return None


@dataclass(repr=False)
class Grant:
    actor: object
    identity: str
    member: str
    join_event: str
    chain: tuple
    issued: float


@dataclass(repr=False)
class Conference:
    name: str = field(default_factory=lambda: ROOM_PREFIX + secrets.token_urlsafe(18))
    sid: str = ""
    grants: dict = field(default_factory=dict)
    retired: bool = False

    def retire(self):
        # Drop all participants before attempting cleanup. Do not resurrect grants
        # if the provider returns from an outage with stale room state.
        self.retired = True
        self.grants.clear()


class ConferenceAuthority:
    def __init__(self, relay, config, media=None):
        self.relay, self.api = relay, relay.api
        self.service = origin(config["service_url"], "https")
        self.transport = origin(config["sfu_url"], "wss")
        self.volatile_membership = config.get("volatile_membership", False)
        if type(self.volatile_membership) is not bool:
            raise ValueError("Conference volatile_membership must be a boolean")
        self.max_rooms = config.get("max_rooms", MAX_ROOMS)
        if type(self.max_rooms) is not int or not 1 <= self.max_rooms <= MAX_ROOMS:
            raise ValueError("Conference max_rooms must be an integer between 1 and 6")
        self.private_invites = config.get("private_invites", False)
        if type(self.private_invites) is not bool or self.private_invites and (
                not self.volatile_membership or self.max_rooms != 1 or
                (self.transport != "wss://" + urlsplit(self.service).netloc and
                 (self.service, self.transport) != ("https://localhost:8448", "wss://localhost:8449"))):
            raise ValueError("Private invitations require a volatile single-room service on the same host")
        self.media = media if media is not None else MediaServer(config)
        self.sessions = {}
        self.initialized = False
        self.power_edits = {}
        self.lock = DeferredLock()
        self.pending = 0
        self.retry_after = 0.0
        self.idle_check = 0.0
        self.sweeping = False
        # A 20-phone Wi-Fi group may share an address. Each phone coalesces roster reads at 2/s.
        # Keep these admissions isolated from ordinary/legacy call and email budgets.
        self.ip = AddressBudget(per_address=3000, total=18000)
        self.users = AddressBudget(per_address=180, total=18000)
        if self.volatile_membership:
            # In pinned Synapse the spam hook is too late for state-group snapshots and
            # delayed events. create_event invokes this earlier hook before either write.
            self.api.register_third_party_rules_callbacks(check_event_allowed=self.check_room_event,
                                                          on_create_room=self.check_initial_state)
        self.api.register_spam_checker_callbacks(check_event_for_spam=self.member_event)
        for path in ("token", "devices", "enable"):
            self.api.register_web_resource(BASE + path, ConferenceResource(self, path))
        self.api.looping_background_call(self.periodic_sweep, 4000, desc="vellivex_check_conference_admission")

    async def check_initial_state(self, requester, config, is_requester_admin):
        for entry in config.get("initial_state", []):
            if isinstance(entry, dict) and entry.get("type") in CONFERENCE_ROOM_EVENTS:
                raise denied()

    async def check_room_event(self, event, state):
        if event.type in CONFERENCE_ROOM_EVENTS:
            # Raising a fixed error also avoids logging the denied event object.
            raise denied()
        return True, None

    async def member_event(self, event):
        if self.volatile_membership and event.type in CONFERENCE_ROOM_EVENTS:
            return Codes.FORBIDDEN
        if event.type == "m.room.power_levels" and event.room_id in self.power_edits:
            expected = self.power_edits[event.room_id]
            if (not expected or event.sender != expected[0] or event.content != expected[2]
                    or expected[1] not in event.auth_event_ids()):
                return Codes.LIMIT_EXCEEDED
        if event.type != MEMBER_EVENT:
            return "NOT_SPAM"
        device = getattr(event.internal_metadata, "device_id", None)
        if not self.relay.local(event.sender) or not device or not event.is_state():
            return Codes.FORBIDDEN
        expected = f"{event.sender}_{device}_m.call"
        if event.state_key not in (expected, "_" + expected):
            return Codes.FORBIDDEN
        body = event.content
        if body:
            if (body.get("application") != "m.call" or body.get("call_id") != "" or body.get("scope") != "m.room"
                    or body.get("device_id") != device or body.get("membershipID") != f"{event.sender}:{device}"):
                return Codes.FORBIDDEN
            routes = body.get("foci_preferred", [])
            if not isinstance(routes, (tuple, list)) or any(
                    r != {"type":"livekit", "url":self.transport} for r in routes):
                return Codes.FORBIDDEN
        return "NOT_SPAM"

    async def enable(self, body, actor, requester):
        if self.volatile_membership:
            # No state-event permission is needed to use the active-only devices lease.
            raise denied()
        room, expected = body["room"], body["expectedPowerEvent"]
        if (not isinstance(room, str) or not re.fullmatch(r"![!-~]{1,254}", room)
                or not isinstance(expected,str) or not re.fullmatch(r"\$[!-~]{1,254}", expected)):
            raise invalid()
        if requester.shadow_banned or actor not in await self.policy(room, {actor}):
            raise denied()
        hs = self.api._hs
        role, creation = ("m.room.power_levels", ""), ("m.room.create", "")
        if room in self.power_edits:
            raise busy()
        self.power_edits[room] = None
        try:
            # Native writers hold the room's read lock through persistence. Drain writes which
            # were admitted before our power-event gate. Release the barrier before sending:
            # native persistence itself takes this lock in read mode.
            async with hs.get_worker_locks_handler().acquire_read_write_lock(
                    NEW_EVENT_DURING_PURGE_LOCK_NAME, room, write=True):
                state = await self.api.get_room_state(room, [role, creation])
                if role not in state or creation not in state or state[creation].sender != actor.user:
                    raise denied()
                power = state[role]
                if power.event_id != expected:
                    raise SynapseError(409, "Group permissions changed. Refresh and try again.")
                levels = dict(power.content)
                events = dict(levels.get("events", {}))
                if events.get(MEMBER_EVENT) == 0:
                    return {"eventId": expected}
                events[MEMBER_EVENT] = 0
                levels["events"] = events
                self.power_edits[room] = (actor.user, expected, levels)
            event, _ = await hs.get_event_creation_handler().create_and_send_nonmember_event(
                requester=requester, event_dict={"type": role[0], "room_id": room,
                    "sender": actor.user, "state_key": "", "content": levels})
            return {"eventId": event.event_id}
        finally:
            self.power_edits.pop(room, None)

    def capabilities(self):
        # An older client must reject this transport before trying a persistent membership write.
        return {"protocol": VOLATILE_PROTOCOL if self.volatile_membership else "matrixrtc",
                "maxParticipants": PARTICIPANTS,
                "serviceUrl": self.service, "sfuUrl": self.transport,
                **({"privateInvites": PRIVATE_INVITES} if self.private_invites else {})}

    async def rpc(self, operation, **fields):
        try:
            return await self.api.defer_to_thread(self.media.request, operation, **fields)
        except Exception:
            # A dead control bridge must not queue a separate four-second timeout per caller.
            # Revocation and sweep work can still run while admissions are paused.
            self.retry_after = time.monotonic() + 5
            raise

    @asynccontextmanager
    async def admission(self):
        if self.pending >= 2 * PARTICIPANTS * self.max_rooms:
            raise limited()
        self.pending += 1
        try:
            async with self.lock:
                if time.monotonic() < self.retry_after:
                    raise SynapseError(503, "Conference unavailable.", Codes.UNKNOWN)
                yield
        finally:
            self.pending -= 1

    async def policy(self, room, actors):
        if room.startswith("vpc1."):
            # Only participating devices present this bearer invitation. Never look up
            # a chat, roster, invitations or persistent join events for a private call.
            # An admitted media seat is not sufficient to receive a frame key. Each
            # endpoint independently requires the reviewed roster and device proofs.
            if not self.private_invites or not private_slot_current(room):
                return {}

            def callers(txn):
                result = {}
                for actor in actors:
                    chain = device_chain(txn, actor)
                    if chain:
                        result[actor] = ("private", chain)
                return result

            result = await self.api.run_db_interaction("vellivex_private_call_devices", callers)
            return result if private_slot_current(room) else {}
        users = [a.user for a in actors]
        encrypt, rules, create, tomb = ((t, "") for t in (
            "m.room.encryption", "m.room.join_rules", "m.room.create", "m.room.tombstone"))
        state = await self.api.get_room_state(room, [encrypt, rules, create, tomb,
                                                     *(("m.room.member", u) for u in users)])
        if (encrypt not in state or state[encrypt].content.get("algorithm") != "m.megolm.v1.aes-sha2"
                or rules not in state or state[rules].content.get("join_rule") != "invite"
                or create not in state or state[create].content.get("type") is not None or tomb in state):
            return {}
        summary = await self.api._store.get_room_summary(room)
        joined = summary.get("join")
        if not joined or not 2 <= joined.count <= 100:
            return {}

        def check(txn):
            result = {}
            for actor in actors:
                member = state.get(("m.room.member", actor.user))
                if member and member.content.get("membership") == "join":
                    chain = device_chain(txn, actor)
                    if chain:
                        result[actor] = (member.event_id, chain)
            return result
        return await self.api.run_db_interaction("vellivex_conference_trust", check)

    async def close(self, room, call):
        # Retiring the opaque SFU name before deleting it prevents reuse of tickets that were
        # issued just before revocation. The SFU must have room.auto_create disabled.
        call.retire()
        await self.rpc("close", name=call.name)
        if self.sessions.get(room) is call:
            del self.sessions[room]

    async def initialize(self):
        if not self.initialized:
            # A Synapse restart loses the volatile authorisations. Remove its old SFU rooms
            # before allowing fresh admissions; no call-detail log or persistent roster.
            for name in await self.rpc("rooms"):
                await self.rpc("close", name=name)
            self.initialized = True

    async def current(self, room, call, extra=None):
        if call.retired:
            await self.close(room, call)
            raise denied()
        actors = {grant.actor for grant in call.grants.values()}
        if extra:
            actors.add(extra)
        try:
            allowed = await self.policy(room, actors)
        except Exception:
            await self.close(room, call)
            raise denied() from None
        if any(allowed.get(g.actor) != (g.join_event, g.chain) for g in call.grants.values()):
            await self.close(room, call)
            raise denied()
        return allowed

    async def periodic_sweep(self):
        # Idle list requests also spend the shared signalling budget. Always sweep
        # on startup, on the next tick with a call, and before creating a first room.
        if self.sweeping or (not self.sessions and time.monotonic() < self.idle_check):
            return
        self.sweeping = True
        try:
            await self.sweep()
            self.idle_check = time.monotonic() + (300 if self.initialized else 30)
        finally:
            self.sweeping = False

    async def sweep(self):
        async with self.lock:
            try:
                await self.initialize()
                names = await self.rpc("rooms")
                # Clean up any late creation after a lost reply. A failed cleanup
                # also leaves the provider's available capacity unknown.
                for name in names.difference(call.name for call in self.sessions.values()):
                    await self.rpc("close", name=name)
            except Exception:
                # The provider might have restarted or retained the old media sessions.
                # Require a complete cleanup before any more tickets or leases. Returning
                # here also keeps the periodic sweep alive and provider errors private.
                self.initialized = False
                for call in self.sessions.values():
                    call.retire()
                self.sessions.clear()
                return
            for room, call in list(self.sessions.items()):
                if call.name not in names:
                    call.retire()
                    del self.sessions[room]
                    continue
                try:
                    await self.current(room, call)
                    await self.active(call)
                except Exception:
                    # A current() rejection has already removed the room. A failed media lookup
                    # retires it here. Keep processing other rooms even if a close must retry.
                    if self.sessions.get(room) is call:
                        try:
                            await self.close(room, call)
                        except Exception:
                            call.retire()

    async def active(self, call):
        try:
            connected = await self.rpc("roster", name=call.name)
            eligible = {grant.identity for grant in call.grants.values()}
            if (call.retired or len(connected) > PARTICIPANTS or not eligible.issuperset(connected)
                    or len(set(connected.values())) != len(connected) or not all(connected.values())):
                raise RuntimeError("Unverified media roster")
        except Exception:
            # Do not return a partial audience or reuse a previously issued authorization.
            # The sweep deletes the room even if the control service is unavailable now.
            call.retire()
            raise SynapseError(503, "Conference unavailable.", Codes.UNKNOWN) from None
        now = time.monotonic()
        for user, grant in list(call.grants.items()):
            # Allow the real SFU's default token-validation clock leeway before switching
            # a user's device/member binding. Actual seats are counted by the SFU itself.
            if grant.identity not in connected and now - grant.issued > JOIN_SECONDS + 60:
                del call.grants[user]
        return connected

    async def handle(self, operation, body, actor):
        room = body.get("room_id" if operation == "token" else "room")
        private = self.private_invites and private_slot_current(room)
        if not private and (not isinstance(room, str) or not re.fullmatch(r"![!-~]{1,254}", room)):
            raise invalid()
        if operation == "token":
            member = body["member_id"]
            if (member != f"{actor.user}:{actor.device}"
                    or body["slot_id"] not in SLOTS or body["url"] != self.transport
                    or body.get("server_name", "") not in ("", actor.user.split(":", 1)[1])):
                raise denied()
            identity = identity_for(actor.user, member)
        async with self.admission():
            call = self.sessions.get(room)
            allowed = await self.current(room, call, actor) if call else await self.policy(room, {actor})
            if actor not in allowed:
                raise denied()
            if operation == "devices":
                if not call or actor.user not in call.grants or call.grants[actor.user].actor != actor:
                    raise denied()
                active = await self.active(call)
                if call.grants.get(actor.user) is None or call.grants[actor.user].identity not in active:
                    return {"epoch": call.sid, "devices": []}
                if self.volatile_membership:
                    # The SFU read awaited network I/O. Recheck the same Matrix join,
                    # device and token bindings before using this as the widget roster.
                    await self.current(room, call)
                return {"epoch": call.sid, "devices": sorted([g.actor.user, g.actor.device, active[g.identity], g.member]
                                                            for g in call.grants.values() if g.identity in active)}
            if call is None:
                if not self.sessions:
                    # A denied request shouldn't spend the metered socket allowance.
                    # Never trust a cached idle room list for a new admission.
                    self.initialized = False
                await self.initialize()
                if len(self.sessions) >= self.max_rooms:
                    raise limited()
                call = Conference()
                # Record before network I/O: a lost create response must not leave an unowned room.
                self.sessions[room] = call
                try:
                    call.sid = await self.rpc("create", name=call.name)
                except Exception:
                    call.retire()
                    raise
            existing = call.grants.get(actor.user)
            if existing and (existing.actor != actor or existing.identity != identity):
                raise busy()
            if private and not existing:
                # The SFU still enforces 20 seats atomically. Avoid issuing a
                # useless extra ticket to a full room and bound idle grants.
                active = await self.active(call)
                if len(active) >= PARTICIPANTS or len(call.grants) >= 100:
                    raise limited()
            check = await self.current(room, call, actor)
            if actor not in check or check[actor] != allowed[actor]:
                raise denied()
            event, chain = check[actor]
            call.grants[actor.user] = Grant(actor, identity, member, event, chain, time.monotonic())
            return {"jwt": self.media.token(call.name, identity)}


class ConferenceResource(DirectServeJsonResource):
    def __init__(self, conference, operation):
        super().__init__()
        self.conference, self.operation = conference, operation

    async def _async_render_POST(self, request):
        relay = self.conference.relay
        admit(request, self.conference.ip)
        actor = await relay.authenticated(request)
        try:
            self.conference.users.admit(actor.user)
        except RateLimited:
            raise limited() from None
        if self.operation == "enable":
            body = require_fields(request, {"room", "expectedPowerEvent"})
            return 200, await self.conference.enable(body, actor, request.requester)
        body = (require_fields(request, {"room_id", "slot_id", "url", "member_id"}, optional={"server_name"})
                if self.operation == "token" else require_fields(request, {"room"}))
        try:
            return 200, await self.conference.handle(self.operation, body, actor)
        except SynapseError:
            raise
        except Exception:
            # Provider responses can contain session data. Expose no upstream body in logs or replies.
            raise SynapseError(503, "Conference unavailable.", Codes.UNKNOWN) from None
