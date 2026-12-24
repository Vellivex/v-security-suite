# SPDX-License-Identifier: GPL-3.0-or-later
"""Real, disposable Synapse process, private local mailbox and a throwaway pilot issuer."""
from contextlib import closing
import json
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import unittest

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from smoke import http
from test_call_relay_live import port
from test_hardened_pilot import claims

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER))
from dev_server import configure
from vellivex_hardened_pilot import GrandfatheredAccounts, ISSUER
from vellivex_profiles import CONSENT, PREFIX


class LoopbackReplacement(unittest.TestCase):
    def test_new_identity_isolated_from_real_old_rooms_devices_and_keys(self):
        data = Path(self.enterContext(TemporaryDirectory()))
        email = "rotate@example.test"
        number = port()
        origin = f"http://127.0.0.1:{number}"
        previous = os.umask(0o077)
        try:
            config = configure(data, number)
        finally:
            os.umask(previous)
        contents = json.loads(config.read_text())
        contents["modules"][0]["config"]["profile_replacement_test_accounts"] = [email]
        config.write_text(json.dumps(contents))
        issuer = ec.generate_private_key(ec.SECP256R1())
        key = data / ISSUER
        key.write_bytes(issuer.private_bytes(serialization.Encoding.PEM,
                        serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        key.chmod(0o600)
        synapse = subprocess.Popen([sys.executable, "-B", "-m", "synapse.app.homeserver",
                                    "--config-path", str(config)], cwd=data,
                                    env=dict(os.environ, PYTHONPATH=str(SERVER)), stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL)
        try:
            for _ in range(160):
                self.assertIsNone(synapse.poll(), "Isolated Synapse failed to start")
                try:
                    if http("GET", origin, "/_matrix/client/versions")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(.25)
            else:
                self.fail("Local server unavailable")
            base = "/_synapse/client/vellivex/"
            mx = "/_matrix/client/v3/"

            def challenge(path, access=None):
                # Age previous synthetic requests to keep the real resend throttle intact.
                with closing(sqlite3.connect(data / "email.sqlite")) as db, db:
                    db.execute("UPDATE challenges SET created_at=created_at-65")
                status, request = http("POST", origin, path, {"email": email}, access)
                self.assertEqual(status, 200)
                letter = data / "mail" / (request["challenge_id"] + ".json")
                return dict(request, code=json.loads(letter.read_text())["code"])

            def login(device):
                request = challenge(base + "email/request")
                status, proof = http("POST", origin, base + "email/verify", request)
                self.assertEqual(status, 200)
                status, session = http("POST", origin, mx + "login", {"type": "m.login.token",
                    "token": proof["login_token"], "device_id": device})
                self.assertEqual(status, 200)
                return session

            old = login("OLD")
            user, token = old["user_id"], old["access_token"]
            with closing(sqlite3.connect(data / "homeserver.sqlite")) as db:
                registered = db.execute("SELECT creation_ts FROM users WHERE name=?", (user,)).fetchone()[0]
            cohort = GrandfatheredAccounts(data, bytes.fromhex((data / "identity-secret").read_text()))
            with cohort.locked():
                cohort.initialize([(user, registered)], "synthetic", 1, issuer)
            status, room = http("POST", origin, mx + "createRoom", {"preset": "private_chat"}, token)
            self.assertEqual(status, 200)
            self.assertIn("room_id", room)
            self.assertTrue(http("POST", origin, base + "erasure/status", {}, token)[1]["replace_profile_v1"])
            req = challenge(PREFIX + "request", token)
            receipt = {"credential": secrets.token_urlsafe(32)}
            result = http("POST", origin, PREFIX + "confirm", dict(req, **receipt, consent=CONSENT), token, timeout=20)
            self.assertEqual(result, (200, {"state": "complete", "profile_replacement": 1}))
            self.assertEqual(http("POST", origin, PREFIX + "status", receipt), result)
            self.assertIn(http("GET", origin, mx + "account/whoami", bearer=token)[0], (401, 403))
            new = login("NEW")
            self.assertNotEqual(new["user_id"], user)
            current = new["access_token"]
            self.assertEqual(http("GET", origin, mx + "joined_rooms", bearer=current), (200, {"joined_rooms": []}))
            status, devices = http("GET", origin, mx + "devices", bearer=current)
            self.assertEqual([d["device_id"] for d in devices["devices"]], ["NEW"])
            self.assertEqual(http("GET", origin, mx + "room_keys/version", bearer=current)[0], 404)
            status, grant = http("POST", origin, base + "hardened/status", {}, current)
            self.assertEqual((status, grant["state"], grant["complimentary"]), (200, "active", True))
            self.assertEqual(claims(grant["entitlement"], issuer)[1], new["user_id"])
        finally:
            synapse.terminate()
            synapse.wait(timeout=15)
