# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise call signalling against real Synapse room state and sessions on loopback."""
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from urllib.parse import quote

from smoke import http


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class CallProtocolIntegration(unittest.TestCase):
    def test_real_room_and_device_membership(self):
        server_port, mail_port = port(), port()
        while mail_port == server_port:
            mail_port = port()
        origin = f"http://127.0.0.1:{server_port}"
        mailbox = f"http://127.0.0.1:{mail_port}"
        server = Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory() as tmp:
            process = subprocess.Popen([sys.executable, str(server / "dev_server.py"), "--state-dir", tmp,
                                        "--port", str(server_port), "--mailbox-port", str(mail_port)],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                for _ in range(160):
                    if process.poll() is not None:
                        self.fail("Isolated Synapse failed to start")
                    try:
                        if http("GET", origin, "/_matrix/client/versions")[0] == 200:
                            break
                    except OSError:
                        pass
                    time.sleep(0.25)
                else:
                    self.fail("Isolated Synapse startup timed out")
                key = (Path(tmp) / "mailbox-key").read_text().strip()
                mx = "/_matrix/client/v3/"
                def login(email, device):
                    path = "/_synapse/client/vellivex/email/"
                    code, challenge = http("POST", origin, path+"request", {"email":email})
                    if code == 429:
                        # Production's one-minute per-email challenge interval also applies to this isolated fixture.
                        time.sleep(61)
                        code, challenge = http("POST", origin, path+"request", {"email":email})
                    self.assertEqual(code, 200)
                    code, mail = http("GET", mailbox, "/"+challenge["challenge_id"], bearer=key)
                    self.assertEqual(code, 200)
                    code, proof = http("POST", origin, path+"verify", {**challenge, "code":mail["code"]})
                    self.assertEqual(code, 200)
                    code, session = http("POST", origin, mx+"login", {"type":"m.login.token",
                        "token":proof["login_token"], "device_id":device})
                    self.assertEqual(code, 200)
                    return session

                alice = login("call-a@example.test", "A")
                bob = login("call-b@example.test", "B")
                alternate = login("call-b@example.test", "C")
                status, response = http("POST", origin, mx+"createRoom", {"preset":"trusted_private_chat",
                    "is_direct":True, "invite":[bob["user_id"]], "initial_state":[{"type":"m.room.encryption",
                    "state_key":"", "content":{"algorithm":"m.megolm.v1.aes-sha2"}}]}, alice["access_token"])
                self.assertEqual(status, 200)
                room = response["room_id"]
                room_path = mx + "rooms/" + quote(room, safe="") + "/"
                call_id = secrets.token_urlsafe(16)
                base = "/_synapse/client/vellivex/call/"
                def call(op, account, **fields):
                    return http("POST", origin, base+op, {"id":call_id, **fields}, account["access_token"])

                self.assertEqual(http("POST", origin, base+"poll", {})[0], 401)
                self.assertEqual(call("create", alice, room=room, peer=bob["user_id"])[0], 403)
                self.assertEqual(http("POST", origin, room_path+"join", {}, bob["access_token"])[0], 200)
                self.assertEqual(call("create", alice, room=room, peer=bob["user_id"]), (200, {}))
                # A pending read must return even when there is no acceptance yet.
                self.assertEqual(call("poll", alice, after=0), (200, {"events":[], "ended":False}))
                offer = secrets.token_urlsafe(80)
                self.assertEqual(call("send", alice, data=offer), (200, {}))
                self.assertEqual(call("poll", alternate, after=0), (200, {"events":[], "ended":False}))
                self.assertEqual(call("send", bob, data=secrets.token_urlsafe(40)), (200, {}))
                self.assertEqual(call("poll", bob, after=0), (200, {"events":[{"seq":1,"data":offer}], "ended":False}))
                self.assertEqual(call("poll", alternate, after=0)[0], 403)
                self.assertEqual(call("poll", alice, after=1), (200, {"events":[], "ended":False}))
                self.assertEqual(http("POST", origin, room_path+"leave", {}, bob["access_token"])[0], 200)
                self.assertEqual(call("poll", alice, after=0)[0], 403)
            finally:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
