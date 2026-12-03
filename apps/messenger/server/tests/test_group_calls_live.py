# SPDX-License-Identifier: GPL-3.0-or-later
"""Four isolated Matrix users and five real devices exercise the authenticated three-seat protocol."""
import base64
import hashlib
import itertools
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time
import unittest
from urllib.parse import quote

from canonicaljson import encode_canonical_json
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from nacl.public import PrivateKey
from nacl.signing import SigningKey

from smoke import http
from test_call_relay_live import port
from vellivex_group_calls import BASE


def b64(data, url=False):
    encode = base64.urlsafe_b64encode if url else base64.b64encode
    return encode(data).decode().rstrip("=")


class GroupCallMatrixIntegration(unittest.TestCase):
    def setUp(self):
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.state = Path(state.name)
        api_port, mail_port = port(), port()
        while mail_port == api_port:
            mail_port = port()
        self.origin, self.mail = f"http://127.0.0.1:{api_port}", f"http://127.0.0.1:{mail_port}"
        server = Path(__file__).resolve().parents[1]
        process = subprocess.Popen([sys.executable, str(server / "dev_server.py"), "--state-dir", state.name,
                                    "--port", str(api_port), "--mailbox-port", str(mail_port), "--group-call-pilot"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        def stop():
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        self.addCleanup(stop)
        for _ in range(150):
            if process.poll() is not None:
                self.fail("Isolated Synapse stopped")
            try:
                if http("GET", self.origin, "/_matrix/client/versions")[0] == 200:
                    break
            except OSError:
                pass
            time.sleep(.2)
        else:
            self.fail("Isolated Synapse never became ready")
        self.mail_key = (self.state / "mailbox-key").read_text().strip()

    def matrix(self, method, path, body, session=None):
        return http(method, self.origin, "/_matrix/client/v3/"+path, body,
                    session["access_token"] if session else None)

    def login(self, label, device):
        email = label+"@example.test"
        email_api = "/_synapse/client/vellivex/email/"
        status, challenge = http("POST", self.origin, email_api+"request", {"email": email})
        if status == 429:
            time.sleep(61)
            status, challenge = http("POST", self.origin, email_api+"request", {"email": email})
        self.assertEqual(status, 200)
        status, mail = http("GET", self.mail, "/"+challenge["challenge_id"], bearer=self.mail_key)
        self.assertEqual(status, 200)
        status, proof = http("POST", self.origin, email_api+"verify", {**challenge,"code":mail["code"]})
        self.assertEqual(status, 200)
        status, account = self.matrix("POST", "login", {"type":"m.login.token","token":proof["login_token"],
                                                        "device_id":device})
        self.assertEqual(status, 200)
        return account

    def upload_keys(self, account):
        user, device = account["user_id"], account["device_id"]
        signing = SigningKey.generate()
        keys = {"user_id":user, "device_id":device, "algorithms":["m.olm.v1.curve25519-aes-sha2","m.megolm.v1.aes-sha2"],
                "keys":{"curve25519:"+device:b64(bytes(PrivateKey.generate().public_key)),
                        "ed25519:"+device:b64(bytes(signing.verify_key))}}
        signature = signing.sign(encode_canonical_json(keys)).signature
        keys["signatures"] = {user: {"ed25519:"+device:b64(signature)}}
        self.assertEqual(self.matrix("POST", "keys/upload", {"device_keys":keys}, account)[0], 200)
        return keys

    def call(self, operation, principal, **body):
        return http("POST", self.origin, BASE+operation, body, principal["access_token"] if principal else None)

    def test_authority_on_real_encrypted_group_and_matrix_devices(self):
        self.assertEqual(self.call("capabilities", None)[0], 401)
        alice, bob, carol, outsider = [self.login(name, name.upper()) for name in ("alice","bob","carol","other")]
        second_bob = self.login("bob", "SECOND")
        self.assertEqual(self.call("capabilities", alice)[0], 403)
        people = [alice, bob, carol]
        keys = [self.upload_keys(p) for p in [*people, outsider, second_bob]]
        self.assertEqual(self.call("capabilities", alice), (200, {"version":1,"maxMembers":3,"inviteStatus":True}))
        users = [p["user_id"] for p in people]
        status, queried = self.matrix("POST", "keys/query", {"device_keys":dict.fromkeys(users, [])}, alice)
        self.assertEqual(status, 200)
        for account, original in zip(people, keys):
            name, device = account["user_id"], account["device_id"]
            self.assertEqual(queried["device_keys"][name][device]["keys"],original["keys"])
        status, room_json = self.matrix("POST","createRoom", {"preset":"private_chat", "name":"Three-person pilot",
            "invite":users[1:], "initial_state":[{"type":"m.room.encryption","state_key":"",
                                                   "content":{"algorithm":"m.megolm.v1.aes-sha2"}}]}, alice)
        self.assertEqual(status, 200)
        room = room_json["room_id"]
        room_path = "rooms/"+quote(room, safe="")+"/"
        call_id = secrets.token_urlsafe(16)
        def op(name, p, **fields):
            return self.call(name, p, id=call_id, **fields)
        self.assertEqual(op("create", alice, room=room, users=users)[0], 403)
        for p in people[1:]:
            self.assertEqual(self.matrix("POST", room_path+"join", {}, p)[0], 200)
        status, body = op("create", alice, room=room, users=users)
        self.assertEqual(status, 200)
        binding = body["binding"]
        self.assertEqual(binding[0], room)
        self.assertEqual([member[0] for member in binding[2]], sorted(users))
        self.assertTrue(all(member[1].startswith("$") for member in binding[2]))
        self.assertEqual(op("lease", outsider)[0], 403)
        self.assertEqual(op("lease", bob)[0], 403)
        probe = {"status":True, "binding":binding, "caller":users[0]}
        self.assertEqual(op("lease", bob, **probe), (200, {"ringing":True}))
        self.assertEqual(op("lease", bob, **{**probe, "caller":users[2]}), (200, {"ringing":False}))
        self.assertEqual(op("lease", outsider, **probe)[0], 403)
        self.assertEqual(op("lease", bob)[0], 403)
        self.assertEqual(op("end", bob, epoch=secrets.token_urlsafe(18))[0], 404)
        ephemeral = [ec.generate_private_key(ec.SECP256R1()) for _ in people]
        seat_keys = [b64(key.public_key().public_bytes(serialization.Encoding.X962,
                                                       serialization.PublicFormat.UncompressedPoint), True)
                     for key in ephemeral]
        for i, p in enumerate(people):
            self.assertEqual(op("accept",p,key=seat_keys[i]),(200,{}))
            if i < 2:
                self.assertEqual(op("send",alice,to=users[1],data=secrets.token_urlsafe(50))[0],403)
        self.assertEqual(op("lease", second_bob)[0],403)
        self.assertEqual(op("accept", second_bob,key=seat_keys[1])[0],403)
        status, lease = op("lease", alice)
        self.assertEqual(status,200)
        self.assertEqual(lease,{"binding":binding,"devices":sorted([u,p["device_id"],k]
                         for u,p,k in zip(users,people,seat_keys))})
        # Use independently derived pair keys in all six directions. The opaque payload is never echoed to its sender.
        for i,j in itertools.permutations(range(3),2):
            left, right = users[i], users[j]
            context = encode_canonical_json([call_id,binding,left,right])
            def cipher(private, public):
                shared = private.exchange(ec.ECDH(), public.public_key())
                key = HKDF(algorithm=hashes.SHA256(),length=32,salt=hashlib.sha256(context).digest(),
                           info=b"synthetic Matrix integration").derive(shared)
                return AESGCM(key)
            nonce = secrets.token_bytes(12)
            tag = ("signal from seat "+str(i)).encode()
            box = b64(nonce+cipher(ephemeral[i],ephemeral[j]).encrypt(nonce,tag,context),True)
            self.assertEqual(op("send",people[i],to=right,data=box),(200,{}))
            self.assertEqual(op("send",people[i],to=right,data=box),(200,{}))
            status,page = op("poll",people[j],**{"from":left,"after":0})
            self.assertEqual((status,page),(200,{"events":[{"seq":1,"data":box}]}))
            raw = base64.urlsafe_b64decode(page["events"][0]["data"]+"===")
            self.assertEqual(cipher(ephemeral[j],ephemeral[i]).decrypt(raw[:12],raw[12:],context),tag)
            self.assertEqual(op("poll",people[j],**{"from":left,"after":1}),(200,{"events":[]}))
        # A fourth invitation followed by immediate rejection still changes the room's generation.
        self.assertEqual(self.matrix("POST",room_path+"invite",{"user_id":outsider["user_id"]},alice)[0],200)
        self.assertEqual(self.matrix("POST",room_path+"leave",{},outsider)[0],200)
        self.assertEqual(op("lease",alice)[0],403)
        self.assertEqual(op("lease",bob)[0],404)
        call_id = secrets.token_urlsafe(16)
        self.assertEqual(op("create",alice,room=room,users=users)[0],200)
        for p,k in zip(people,seat_keys):
            self.assertEqual(op("accept",p,key=k),(200,{}))
        # Bob logs out. Carol must not read an earlier pending signal or wait for Bob's 8-second heartbeat.
        self.assertEqual(op("send",alice,to=users[2],data=secrets.token_urlsafe(64))[0],200)
        self.assertEqual(self.matrix("POST","logout",{},bob)[0],200)
        self.assertEqual(op("poll",carol,**{"from":users[0],"after":0})[0],403)
        self.assertEqual(op("lease",alice)[0],404)
