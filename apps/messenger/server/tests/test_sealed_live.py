# SPDX-License-Identifier: GPL-3.0-or-later
"""A genuine local Synapse session for the private mailbox. Only disposable test accounts."""
import hashlib
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import unittest

from smoke import http
from test_call_relay_live import port
from vellivex_sealed import Application, Mailboxes, Matrix, SEALED, Server, encoded

MX = "/_matrix/client/v3/"


class LocalDelivery(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.state = Path(temporary.name)
        api, mail = port(), port()
        while mail == api:
            mail = port()
        self.origin = f"http://127.0.0.1:{api}"
        self.mail = f"http://127.0.0.1:{mail}"
        self.matrix = Matrix("vellivex-dev.local", api)
        server = Path(__file__).resolve().parents[1] / "dev_server.py"
        process = subprocess.Popen([sys.executable, "-B", str(server), "--state-dir", temporary.name,
                                    "--port", str(api), "--mailbox-port", str(mail)],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.addCleanup(self.stop, process)
        for _ in range(160):
            self.assertIsNone(process.poll(), "Isolated server stopped unexpectedly")
            try:
                if http("GET", self.origin, "/_matrix/client/versions")[0] == 200:
                    break
            except OSError:
                pass
            time.sleep(0.25)
        else:
            self.fail("Could not start local Synapse")
        self.secret = (self.state / "mailbox-key").read_text().strip()

    def stop(self, process):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def login(self, name):
        auth = "/_synapse/client/vellivex/email/"
        code, challenge = http("POST", self.origin, auth + "request", {"email": name + "@example.test"})
        self.assertEqual(code, 200)
        code, email = http("GET", self.mail, "/" + challenge["challenge_id"], bearer=self.secret)
        self.assertEqual(code, 200)
        code, proof = http("POST", self.origin, auth + "verify", {**challenge, "code": email["code"]})
        self.assertEqual(code, 200)
        code, session = http("POST", self.origin, MX + "login", {"type": "m.login.token",
                                                                 "token": proof["login_token"]})
        self.assertEqual(code, 200)
        return session

    def test_matrix_auth_opaque_mail_and_logout(self):
        alice, bob = self.login("recipient"), self.login("other")
        token = alice["access_token"]
        user, device, key_query = self.matrix.authenticate(token)
        self.assertEqual((user, device), (alice["user_id"], alice["device_id"]))
        self.assertEqual(set(key_query()["device_keys"]), {user})
        state = self.state / "private"
        state.mkdir(mode=0o700)
        app = Application(Mailboxes.init(state), self.matrix)
        with Server(app, 0) as listener:
            path = f"http://127.0.0.1:{listener.server_port}"
            thread = threading.Thread(target=listener.serve_forever)
            thread.start()
            try:
                def post(op, body, status=200, access_token=None):
                    code, reply = http("POST", path, SEALED + op, body, bearer=access_token)
                    self.assertEqual(code, status)
                    return reply

                read = secrets.token_bytes(32)
                box = encoded(hashlib.sha256(read).digest())
                owner = {"read": encoded(read), "mailbox": box}
                share = {"access": secrets.token_urlsafe(32), "mailbox": box}
                message = {"id": secrets.token_urlsafe(16), "data": secrets.token_urlsafe(100)}
                post("provision", {**owner, **share}, 401)
                post("provision", {**owner, **share}, access_token=token)
                post("send", {**share, **message}, 400, bob["access_token"])
                post("send", {**share, **message})
                post("poll", owner, 404, bob["access_token"])
                self.assertEqual(post("poll", owner, access_token=token), {"messages": [message], "more": False})
                post("ack", dict(owner, ids=[message["id"]]), access_token=token)
                self.assertEqual(post("poll", owner, access_token=token), {"messages": [], "more": False})
                self.assertEqual(http("GET", self.origin, MX + "joined_rooms", bearer=token), (200, {"joined_rooms": []}))
                self.assertEqual(http("POST", self.origin, MX + "logout", {}, bearer=token)[0], 200)
                post("poll", owner, 401, token)
                post("revoke", owner, 401, token)
                post("revoke", owner, 404, bob["access_token"])
            finally:
                listener.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()
