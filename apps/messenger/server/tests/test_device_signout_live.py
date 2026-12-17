# SPDX-License-Identifier: GPL-3.0-or-later
"""Run with VELLIVEX_DEVICE_SIGNOUT_TEST=1 against a fresh local-only Synapse."""
from pathlib import Path
import os
import secrets
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import unittest
from urllib.parse import quote

sys.path.insert(0, str(Path(__file__).resolve().parent))
from smoke import http


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@unittest.skipUnless(os.environ.get("VELLIVEX_DEVICE_SIGNOUT_TEST") == "1", "requires two normal email cooldowns")
class LocalDeviceSignOutTest(unittest.TestCase):
    def test_two_sessions_only_target_is_disconnected(self):
        with TemporaryDirectory() as directory:
            state = Path(directory)
            server, mail = port(), port()
            while mail == server:
                mail = port()
            with (state / "test.log").open("w") as log:
                process = subprocess.Popen([sys.executable, str(Path(__file__).resolve().parents[1] / "dev_server.py"),
                                            "--state-dir", directory, "--port", str(server), "--mailbox-port", str(mail)],
                                           stdout=log, stderr=log)
                try:
                    origin = f"http://127.0.0.1:{server}"
                    for _ in range(90):
                        self.assertIsNone(process.poll())
                        try:
                            if http("GET", origin, "/_matrix/client/versions")[0] == 200:
                                break
                        except OSError:
                            pass
                        time.sleep(.3)
                    else:
                        self.fail("Loopback server did not become ready")
                    self.exercise(origin, f"http://127.0.0.1:{mail}", (state / "mailbox-key").read_text().strip())
                finally:
                    if process.poll() is None:
                        process.terminate()
                    process.wait(timeout=30)

    def exercise(self, origin, mailbox, secret):
        owner_email = f"device-{secrets.token_hex(6)}@example.test"
        matrix, prefix = "/_matrix/client/v3/", "/_synapse/client/vellivex/"

        def ok(method, path, body=None, token=None):
            status, response = http(method, origin, path, body, token)
            self.assertEqual(status, 200, f"{method} returned {status}")
            return response

        def proof(challenge):
            status, delivered = http("GET", mailbox, "/" + challenge["challenge_id"], bearer=secret)
            self.assertEqual(status, 200)
            return {**challenge, "code": delivered["code"]}

        def login():
            challenge = ok("POST", prefix + "email/request", {"email": owner_email})
            grant = ok("POST", prefix + "email/verify", proof(challenge))
            return ok("POST", matrix + "login", {"type": "m.login.token", "token": grant["login_token"]})

        original = login()
        token = original["access_token"]
        room = ok("POST", matrix + "createRoom", {"visibility": "private"}, token)["room_id"]
        route = matrix + "rooms/" + quote(room, safe="") + "/"
        event = ok("PUT", route + "send/m.room.message/one", {"msgtype": "m.text", "body": "Synthetic"}, token)
        identifier = quote(event["event_id"], safe="")
        ok("POST", route + "report/" + identifier, {"reason": "Synthetic", "score": -100}, token)
        ok("PUT", route + "redact/" + identifier + "/remove", {}, token)
        self.assertFalse(ok("GET", route + "event/" + identifier, token=token)["content"])
        time.sleep(61)
        second = login()
        target = second["device_id"]
        self.assertNotEqual(target, original["device_id"])
        self.assertEqual({d["device_id"] for d in ok("GET", matrix + "devices", token=token)["devices"]},
                         {target, original["device_id"]})
        time.sleep(61)
        request = {"device_id": target, "email": owner_email}
        challenge = ok("POST", prefix + "devices/request", request, token)
        body = {**proof(challenge), "device_id": target}
        self.assertEqual(ok("POST", prefix + "devices/confirm", body, token), {"removed": target})
        self.assertEqual(http("GET", origin, matrix + "account/whoami", bearer=second["access_token"])[0], 401)
        self.assertEqual(ok("GET", matrix + "account/whoami", token=token)["device_id"], original["device_id"])


if __name__ == "__main__":
    unittest.main()
