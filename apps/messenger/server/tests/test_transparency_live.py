# SPDX-License-Identifier: GPL-3.0-or-later
"""Disposable real Synapse user, cross-signing key and loopback transparency sidecar."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest

import dev_server
from smoke import http
from test_call_relay_live import port
from vellivex_sealed import Application, Mailboxes, Matrix, Server, TRANSPARENCY
import vellivex_transparency as kt

DOMAIN = "directory.test"
MX = "/_matrix/client/v3/"
EMAIL = "/_synapse/client/vellivex/email/"


class SynapseCommitments(unittest.TestCase):
    def stop(self, process):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.state = Path(temporary.name).resolve()
        api = port()
        self.matrix = Matrix(DOMAIN, api)
        self.origin = f"http://127.0.0.1:{api}"
        mask = os.umask(0o077)
        try:
            config = dev_server.configure(self.state, api)
            fixture = json.loads(config.read_text())
            fixture["server_name"] = DOMAIN
            config.write_text(json.dumps(fixture))
        finally:
            os.umask(mask)
        env = dict(os.environ, PYTHONPATH=str(Path(dev_server.__file__).resolve().parent))
        process = subprocess.Popen([sys.executable, "-B", "-m", "synapse.app.homeserver",
                                    "--config-path", str(config)], env=env, cwd=self.state,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.addCleanup(self.stop, process)
        for _ in range(160):
            self.assertIsNone(process.poll(), "Isolated Synapse stopped unexpectedly")
            try:
                if http("GET", self.origin, "/_matrix/client/versions")[0] == 200:
                    break
            except OSError:
                pass
            time.sleep(0.25)
        else:
            self.fail("Could not start isolated Synapse")

    def session(self):
        code, challenge = http("POST", self.origin, EMAIL + "request", {"email": "publish@example.test"})
        self.assertEqual(code, 200)
        email = json.loads((self.state / "mail" / (challenge["challenge_id"] + ".json")).read_text())
        code, proof = http("POST", self.origin, EMAIL + "verify", {**challenge, "code": email["code"]})
        self.assertEqual(code, 200)
        code, session = http("POST", self.origin, MX + "login", {"type": "m.login.token",
                                                                 "token": proof["login_token"]})
        self.assertEqual(code, 200)
        return session

    def test_real_cross_signing_master_authenticated_publish_and_withdraw(self):
        session = self.session()
        uid, token = session["user_id"], session["access_token"]
        tag = kt.tag_for(uid, DOMAIN)
        state = self.state / "private"
        state.mkdir(mode=0o700)
        pin = kt.Directory.init(state, DOMAIN)
        app = Application(Mailboxes.init(state), self.matrix, kt.Directory(state, DOMAIN))
        with Server(app, 0) as listener:
            path = f"http://127.0.0.1:{listener.server_port}"
            thread = threading.Thread(target=listener.serve_forever, args=(0.05,))
            thread.start()
            try:
                def post(op, bearer=None, expected=200):
                    code, reply = http("POST", path, TRANSPARENCY + op, {}, bearer=bearer)
                    self.assertEqual(code, expected, op)
                    return reply

                self.assertEqual(kt.unpack(post("log"), pin), [])
                post("publish", token, 409)
                key = kt.public(kt.Ed25519PrivateKey.generate())
                raw = kt.b64(key).rstrip("=")
                master = {"user_id": uid, "usage": ["master"], "keys": {"ed25519:" + raw: raw}}
                code, _ = http("POST", self.origin, MX + "keys/device_signing/upload",
                               {"master_key": master}, bearer=token)
                self.assertEqual(code, 200)
                self.assertEqual(kt.unpack(post("log"), pin), [])
                registered = post("publish", token)
                self.assertEqual(post("publish", token), registered)
                self.assertEqual(post("log"), registered)
                self.assertEqual(kt.unpack(registered, pin), [b"\x01" + tag + kt.commitment(tag, key)])
                for secret in (token, uid, raw):
                    self.assertNotIn(secret, json.dumps(registered))
                withdrawn = post("revoke", token)
                self.assertEqual(post("log"), withdrawn)
                self.assertEqual(kt.unpack(withdrawn, pin), kt.unpack(registered, pin) + [b"\x02" + tag + kt.ZERO])
                self.assertEqual(http("POST", self.origin, MX + "logout", {}, bearer=token)[0], 200)
                post("publish", token, 401)
                self.assertEqual(kt.Directory(state, DOMAIN).snapshot(), withdrawn)
            finally:
                listener.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()
