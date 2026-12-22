# SPDX-License-Identifier: GPL-3.0-or-later
"""Real Matrix devices and a loopback LiveKit server. Run with LIVEKIT_SERVER set to the pinned binary."""
import asyncio
import base64
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import AsyncMock
from urllib.parse import quote

import aiohttp
from canonicaljson import encode_canonical_json
import jwt
from livekit.protocol.rtc import SignalResponse
from nacl.signing import SigningKey

from check_volatile import check_fixture
from dev_server import configure
from loopback import prepare
from smoke import http
from test_call_relay_live import port
from test_group_calls_live import GroupCallMatrixIntegration as MatrixFixture
from vellivex_conference import BASE, MEMBER_EVENT, Conference, ConferenceAuthority, MediaServer, identity_for
from synapse.api.errors import SynapseError


def b64(data):
    return base64.b64encode(bytes(data)).decode().rstrip("=")


def sign(document, user, key):
    payload = {k: v for k, v in document.items() if k not in ("signatures", "unsigned")}
    document.setdefault("signatures", {}).setdefault(user, {})["ed25519:" + b64(key.verify_key)] = b64(
        key.sign(encode_canonical_json(payload)).signature)
    return document


class ConferenceMatrixIntegration(unittest.TestCase):
    def matrix(self, method, path, body, session=None):
        return http(method, self.origin, "/_matrix/client/v3/"+path, body,
                    session["access_token"] if session else None, timeout=90)
    upload_keys = MatrixFixture.upload_keys

    @unittest.skipUnless(os.environ.get("LIVEKIT_SERVER"), "Set LIVEKIT_SERVER to inspect a real SFU join response")
    def test_advertised_browser_ice_services_are_private(self):
        async def advertised_urls(origin, ticket):
            async with aiohttp.ClientSession(trust_env=False) as session:
                async with session.ws_connect(origin + "/rtc", headers={"Authorization": "Bearer " + ticket},
                                              params={"protocol": "15", "auto_subscribe": "0"}) as socket:
                    async with asyncio.timeout(10):
                        async for message in socket:
                            self.assertEqual(message.type, aiohttp.WSMsgType.BINARY)
                            response = SignalResponse.FromString(message.data)
                            if response.HasField("join"):
                                return [url for server in response.join.ice_servers for url in server.urls]
            self.fail("The SFU closed signaling before advertising its ICE configuration")

        with tempfile.TemporaryDirectory() as scratch:
            config_file = prepare(Path(scratch) / "conference", signal_port=port(), udp_port=port())
            config = json.loads(config_file.read_text())
            media = MediaServer(config)
            command = [os.environ["LIVEKIT_SERVER"], "--config", str(config_file.parent / "livekit.yaml")]
            with subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
                try:
                    deadline = time.monotonic() + 10
                    while True:
                        self.assertIsNone(process.poll(), "The isolated SFU exited before accepting a join")
                        try:
                            media.request("rooms")
                            break
                        except (OSError, aiohttp.ClientConnectionError):
                            if time.monotonic() >= deadline:
                                self.fail("The isolated SFU did not start")
                            time.sleep(.1)
                    room = "vx-private-ice-" + secrets.token_hex(8)
                    media.request("create", name=room)
                    ticket = media.token(room, "synthetic-browser")
                    urls = asyncio.run(advertised_urls(config["control_url"], ticket))
                    self.assertEqual(urls, ["stun:localhost:3478"])
                finally:
                    process.terminate()

    def test_unix_control_has_no_tcp_fallback(self):
        from aiohttp import web

        async def check(media, socket_path):
            seen = []

            async def rooms(request):
                seen.append((request.path, request.headers.get("Authorization", "").startswith("Bearer ")))
                return web.Response(body=b"", content_type="application/protobuf")

            app = web.Application()
            app.router.add_post("/twirp/livekit.RoomService/ListRooms", rooms)
            server = web.AppRunner(app, access_log=None)
            await server.setup()
            try:
                await web.UnixSite(server, str(socket_path)).start()
                media.control_socket = str(socket_path)
                self.assertEqual(await media._request("rooms"), set())
                self.assertEqual(seen, [("/twirp/livekit.RoomService/ListRooms", True)])
            finally:
                await server.cleanup()
            media.control_socket = str(socket_path) + ".absent"
            with self.assertRaises(aiohttp.client_exceptions.UnixClientConnectorError):
                await media._request("rooms")

        with tempfile.TemporaryDirectory() as tmp:
            config = json.loads(prepare(Path(tmp) / "fixture").read_text())
            config["control_socket"] = "/tmp/other.sock"
            with self.assertRaises(ValueError):
                MediaServer(config)
            config["control_socket"] = "/run/vellivex-sfu/control.sock"
            asyncio.run(check(MediaServer(config), Path(tmp) / "local.sock"))

    def test_lost_authority_retires_existing_media(self):
        authority = ConferenceAuthority.__new__(ConferenceAuthority)
        call = Conference()
        authority.sessions = {"room":call}
        authority.policy = AsyncMock(side_effect=SynapseError(503, "Synthetic unavailable store"))
        authority.rpc = AsyncMock()
        with self.assertRaises(SynapseError):
            asyncio.run(authority.current("room", call))
        self.assertTrue(call.retired)
        self.assertEqual(authority.sessions,{})
        authority.rpc.assert_awaited_once_with("close", name=call.name)

    @unittest.skipUnless(os.environ.get("LIVEKIT_SERVER"), "Set LIVEKIT_SERVER to run the isolated media backend")
    def test_current_verified_members_only_and_revocation(self):
        self.run_fixture(volatile=False)

    def test_volatile_membership_rejects_room_records_before_storage(self):
        # Storage policy must also protect this homeserver when no SFU is available.
        self.run_fixture(volatile=True)

    def run_fixture(self, *, volatile):
        with tempfile.TemporaryDirectory() as scratch:
            self.state = Path(scratch)
            ports = set()
            while len(ports) < 3:
                ports.add(port())
            hs, media, udp = ports
            self.origin = f"http://127.0.0.1:{hs}"
            config = prepare(self.state / "conference", signal_port=media, udp_port=udp,
                             volatile_membership=volatile)
            args = json.loads(config.read_text())
            server = Path(__file__).resolve().parents[2] / "server"
            mask = os.umask(0o077)
            try:
                hs_config = configure(self.state, hs, conference=args)
            finally:
                os.umask(mask)
            settings = json.loads(hs_config.read_text())
            self.shared = secrets.token_hex(32)
            # Only disposable test account provisioning and room setup are accelerated.
            burst = {"per_second": 150, "burst_count": 300}
            settings.update(registration_shared_secret=self.shared, bcrypt_rounds=4,
                            rc_registration=burst, rc_joins_per_room=burst, rc_joins={"local": burst},
                            rc_message=burst, rc_room_creation=burst)
            self.assertEqual(settings["rc_invites"]["per_room"]["burst_count"], 99)
            settings["rc_invites"].update(per_user=burst, per_issuer=burst)
            if volatile:
                # Exercise sticky and delayed APIs even though the new client never needs them.
                settings["experimental_features"]["msc4354_enabled"] = True
            hs_config.write_text(json.dumps(settings))
            commands = [[sys.executable, "-m", "synapse.app.homeserver", "--config-path", str(hs_config)]]
            if not volatile:
                commands.insert(0, [os.environ["LIVEKIT_SERVER"], "--config", str(config.parent / "livekit.yaml")])
            processes = []
            try:
                for cmd in commands:
                    processes.append(subprocess.Popen(cmd, cwd=self.state, env={**os.environ, "PYTHONPATH": str(server)},
                                                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
                for _ in range(160):
                    if any(p.poll() is not None for p in processes):
                        self.fail("Isolated conference server exited")
                    try:
                        if http("GET", self.origin, "/_matrix/client/versions")[0] == 200:
                            break
                    except OSError:
                        pass
                    time.sleep(.25)
                else:
                    self.fail("Isolated server did not start")
                if volatile:
                    self.check_storage_policy(args)
                else:
                    self.exercise(args)
            finally:
                for process in reversed(processes):
                    process.terminate()
                    process.wait(timeout=20)

    def register(self):
        url = "/_synapse/admin/v1/register"
        user, password = "vx_" + secrets.token_hex(16), secrets.token_urlsafe(24)
        status, challenge = http("GET", self.origin, url)
        self.assertEqual(status, 200)
        nonce = challenge["nonce"]
        data = "\0".join((nonce, user, password, "notadmin")).encode()
        mac = hmac.new(self.shared.encode(), data, hashlib.sha1).hexdigest()
        status, account = http("POST", self.origin, url, {"nonce":nonce, "username":user,
                               "password":password, "mac":mac, "admin":False, "device_id":"SYNTHETIC"})
        self.assertEqual(status, 200)
        return account

    def trusted(self, account, device_keys):
        user, device = account["user_id"], account["device_id"]
        master, signing = SigningKey.generate(), SigningKey.generate()
        def record(kind, key):
            pub = b64(key.verify_key)
            return {"user_id": user, "usage": [kind], "keys": {"ed25519:"+pub: pub}}
        idkeys = {"master_key": record("master", master), "self_signing_key": sign(
            record("self_signing", signing), user, master)}
        status, response = self.matrix("POST", "keys/device_signing/upload", idkeys, account)
        self.assertEqual(status, 200, str(response.get("errcode")))
        status, response = self.matrix("POST", "keys/signatures/upload",
                                      {user: {device: sign(device_keys, user, signing)}}, account)
        self.assertEqual((status, response.get("failures")), (200, {}))

    def check_storage_policy(self, config):
        for method, path in (("GET", "/_matrix/client/v1/rtc/transports"),
                             ("POST", BASE + "devices"), ("POST", BASE + "token")):
            status, _ = http(method, self.origin, path, {} if method == "POST" else None)
            self.assertEqual(status, 401, path)
        owner = self.register()
        self.trusted(owner, self.upload_keys(owner))
        access = owner["access_token"]
        status, caps = http("POST", self.origin, "/_synapse/client/vellivex/group-call/v1/capabilities", {}, access)
        self.assertEqual(status, 200)
        self.assertEqual(caps["conference"]["protocol"], "matrixrtc-volatile-v1")
        self.assertEqual(caps["conference"]["maxParticipants"], 20)
        discovered = http("GET", self.origin, "/_matrix/client/v1/rtc/transports", bearer=access)
        self.assertEqual(discovered, (200, {"transports": [{"type": "livekit", "url": config["sfu_url"]}]}))
        self.assertEqual(caps["conference"]["sfuUrl"], config["sfu_url"])
        member = {"application": "m.call", "scope": "m.room", "call_id": "", "device_id": owner["device_id"],
                  "membershipID": owner["user_id"] + ":" + owner["device_id"],
                  "foci_preferred": [{"type": "livekit", "url": config["sfu_url"]}]}
        key = "_" + owner["user_id"] + "_" + owner["device_id"] + "_m.call"
        initial = {"type": MEMBER_EVENT, "state_key": key, "content": member}
        self.assertEqual(self.matrix("POST", "createRoom", {"initial_state": [initial]}, owner)[0], 403)
        room_settings = {"preset": "private_chat", "name": "Storage fixture", "initial_state": [
            {"type": "m.room.encryption", "state_key": "", "content": {"algorithm": "m.megolm.v1.aes-sha2"}}]}
        status, created = self.matrix("POST", "createRoom", room_settings, owner)
        self.assertEqual(status, 200)
        room = created["room_id"]
        path = "rooms/" + quote(room, safe="") + "/"
        self.assertEqual(http("POST", self.origin, BASE + "enable",
                              {"room": room, "expectedPowerEvent": "$prior"}, access)[0], 403)
        # Positive controls use a real room creator with state write permission and a working delayed queue.
        self.assertEqual(self.matrix("PUT", path + "state/m.room.topic/", {"topic": "fixture"}, owner)[0], 200)
        delayed = "?org.matrix.msc4140.delay=60000"
        self.assertEqual(self.matrix("PUT", path + "state/m.room.topic/" + delayed,
                                    {"topic": "scheduled"}, owner)[0], 200)
        state = path + "state/" + MEMBER_EVENT + "/" + quote(key, safe="")
        for suffix, body in (("", member), ("", {}), (delayed, {})):
            self.assertEqual(self.matrix("PUT", state + suffix, body, owner)[0], 403)
        for index, kind in enumerate(("org.matrix.msc4143.rtc.member", "m.rtc.member", "org.matrix.msc4075.call.notify",
                                      "org.matrix.msc4075.rtc.notification", "m.rtc.notification",
                                      "org.matrix.msc4310.rtc.decline", "io.element.call.encryption_keys")):
            target = path + f"send/{kind}/test{index}"
            self.assertEqual(self.matrix("PUT", target + "?org.matrix.msc4354.sticky_duration_ms=30000",
                                         member, owner)[0], 403)
        delayed_path = "/_matrix/client/unstable/org.matrix.msc4140/" + path + "delayed_event/"
        self.assertEqual(http("PUT", self.origin, delayed_path + MEMBER_EVENT + "/leave",
                              {"delay_ms": 60000, "state_key": key, "content": {}}, access)[0], 403)
        self.assertEqual(http("PUT", self.origin, delayed_path + "m.rtc.notification/notice",
                              {"delay_ms": 60000, "content": {}}, access)[0], 403)
        check_fixture(self.state / "homeserver.sqlite")

    def exercise(self, config):
        def post(path, body, principal=None):
            return http("POST", self.origin, BASE + path, body, principal["access_token"] if principal else None)

        alice, bob, outsider = [self.register() for _ in range(3)]
        keys = [self.upload_keys(a) for a in (alice, bob, outsider)]
        self.trusted(alice, keys[0])
        self.trusted(outsider, keys[2])
        status, caps = http("POST", self.origin, "/_synapse/client/vellivex/group-call/v1/capabilities", {},
                            alice["access_token"])
        self.assertEqual((status, caps["maxMembers"], caps["conference"]["maxParticipants"]), (200, 3, 20))
        discovered = http("GET", self.origin, "/_matrix/client/v1/rtc/transports", bearer=alice["access_token"])
        self.assertEqual(discovered, (200, {"transports":[{"type":"livekit","url":config["sfu_url"]}]}))
        def make(members=(bob,), encrypted=True, preset="private_chat", direct=False):
            states = [{"type":"m.room.encryption", "state_key":"", "content":{"algorithm":"m.megolm.v1.aes-sha2"}}]
            body = {"preset": preset, "is_direct": direct, "invite": [person["user_id"] for person in members],
                    "initial_state": states if encrypted else []}
            if not direct:
                body.update(name="Conference fixture", power_level_content_override={"invite":100, "state_default":100})
            status, created = self.matrix("POST", "createRoom", body, alice)
            self.assertEqual(status, 200, created.get("errcode"))
            room = created["room_id"]
            for person in members:
                self.assertEqual(self.matrix("POST", "rooms/"+quote(room, safe="")+"/join", {}, person)[0], 200)
            return room
        contacts = [bob] + [self.register() for _ in range(98)]
        for contact in contacts:
            make([contact], direct=True)
        private = make(contacts)
        clear, public = make(encrypted=False), make(preset="public_chat")
        status, membership = self.matrix("GET", "rooms/"+quote(private, safe="")+"/joined_members", None, alice)
        self.assertEqual(status, 200)
        self.assertEqual(set(membership["joined"]), {person["user_id"] for person in [alice, *contacts]})
        # Existing groups can opt in. Only their real creator may amend the one state-event power.
        state_path = "rooms/"+quote(private, safe="")+"/state"
        status, state = self.matrix("GET",state_path,None,alice)
        self.assertEqual(status,200)
        power = next(e for e in state if e["type"]=="m.room.power_levels" and e["state_key"]=="")
        expected = {"room":private, "expectedPowerEvent":power["event_id"]}
        self.assertEqual(post("enable", expected, outsider)[0],403)
        self.trusted(bob, keys[1])
        self.assertEqual(post("enable", expected, bob)[0],403)
        status, result = post("enable", expected, alice)
        self.assertEqual(status,200)
        after = result["eventId"]
        self.assertNotEqual(after,power["event_id"])
        self.assertEqual(post("enable",expected,alice)[0],409)
        self.assertEqual(post("enable",{"room":private,"expectedPowerEvent":after},alice),(200,{"eventId":after}))
        status, content = self.matrix("GET",state_path+"/m.room.power_levels/",None,alice)
        expected_content = dict(power["content"])
        expected_content["events"]={**expected_content.get("events",{}),MEMBER_EVENT:0}
        self.assertEqual((status,content),(200,expected_content))
        # State write permission only permits the sender's own authenticated Matrix device and SFU.
        def state_key(person):
            return "_"+person["user_id"]+"_"+person["device_id"]+"_m.call"
        member_state = {"application":"m.call", "scope":"m.room", "call_id":"",
                        "device_id":bob["device_id"],"membershipID":bob["user_id"]+":"+bob["device_id"],
                        "foci_preferred":[{"type":"livekit","url":config["sfu_url"]}]}
        def state_put(key, body):
            path=state_path+"/"+MEMBER_EVENT+"/"+quote(key,safe="")
            return self.matrix("PUT",path,body,bob)[0]
        self.assertEqual(state_put(state_key(alice),member_state),403)
        self.assertEqual(state_put(state_key(bob),{**member_state,"device_id":"OTHER"}),403)
        self.assertEqual(state_put(state_key(bob),{**member_state,"foci_preferred":[{"type":"livekit","url":"wss://elsewhere.invalid"}]}),403)
        self.assertEqual(state_put(state_key(bob),member_state),200)
        self.assertEqual(state_put(state_key(bob),{}),200)
        def token(subject, room, member=None, **overrides):
            if member is None:
                member = subject["user_id"]+":"+subject["device_id"] if subject else "unbound"
            return post("token", {"url":config["sfu_url"], "slot_id":"m.call#ROOM", "member_id":member,
                                  "room_id":room, **overrides}, subject)
        self.assertEqual(token(None, private)[0], 401)
        extra_private = make()
        # The nonparticipant can even hold a genuine invitation; only current joined members qualify.
        self.assertEqual(self.matrix("POST", "rooms/"+quote(extra_private,safe="")+"/invite",
                                     {"user_id":outsider["user_id"]}, alice)[0], 200)
        self.assertEqual(token(outsider, extra_private)[0], 403)
        self.assertEqual(token(alice, clear)[0], 403)
        self.assertEqual(token(alice, public)[0], 403)
        self.assertEqual(token(outsider, private)[0], 403)
        unverified = self.register()
        self.upload_keys(unverified)
        eligible = make([bob, unverified])
        self.assertEqual(token(unverified, eligible)[0],403)
        self.assertEqual(token(alice, private, url="wss://other.invalid")[0], 403)
        self.assertEqual(token(alice, private, slot_id="other")[0], 403)
        sfu = MediaServer(config)
        def claims(principal):
            member = principal["user_id"]+":"+principal["device_id"]
            status, body = token(principal, private, member)
            self.assertEqual(status, 200, str(body.get("errcode")))
            key = Path(config["secret_file"]).read_text()
            result = jwt.decode(body["jwt"], key, algorithms=["HS256"], issuer=Path(config["key_file"]).read_text())
            self.assertEqual(result["sub"], identity_for(principal["user_id"], member))
            grant = result["video"]
            self.assertTrue(grant["roomJoin"] and grant["canPublish"] and grant["canSubscribe"])
            self.assertFalse(grant.get("roomAdmin") or grant.get("roomCreate") or grant["canPublishData"])
            return grant["room"]
        room_name = claims(alice)
        self.assertEqual(claims(bob), room_name)
        self.assertEqual(claims(alice), room_name)
        self.assertEqual(token(alice, private, "OTHER")[0], 403)
        self.assertIn(room_name, sfu.request("rooms"))
        status, lease = post("devices", {"room": private}, alice)
        self.assertEqual(status, 200)
        self.assertEqual(lease["devices"], [])  # a bearer and issued ticket are not a live media connection
        self.assertTrue(lease["epoch"])
        self.assertEqual(post("devices", {"room": private}, outsider)[0], 403)
        self.assertEqual(self.matrix("POST", "rooms/"+quote(private, safe="")+"/leave", {}, bob)[0], 200)
        self.assertEqual(token(bob, private)[0], 403)
        deadline = time.monotonic() + 12
        while room_name in sfu.request("rooms") and time.monotonic() < deadline:
            time.sleep(.2)
        self.assertNotIn(room_name, sfu.request("rooms"))
        # The remaining 99 are still a valid group and can obtain a genuinely fresh room alias.
        self.assertNotEqual(claims(alice), room_name)


if __name__ == "__main__":
    unittest.main()
