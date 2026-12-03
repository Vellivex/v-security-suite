# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the installed Alpha15 status protocol with two real sessions on loopback."""
from contextlib import closing
import base64
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
import hashlib
import json
import os
from pathlib import Path
import signal
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from smoke import http
from test_call_relay_live import port

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER / "deploy"))
import hardened_pilot as operator
from hardened_billing import issuer, private_key
from manage import atomic_write, private_read, write_config
from test_hardened_pilot import claims


class PrivatePilotLiveTests(TestCase):
    def test_only_approved_signed_in_account_gets_an_android_compatible_pass(self):
        with TemporaryDirectory() as temp:
            state = Path(temp)
            data = state / "synapse"
            data.mkdir(mode=0o700)
            write_config(data / "homeserver.yaml", {"modules": [{"module":"vellivex_email_auth.EmailCodeModule", "config":{}}]})
            release = state / "test-release.pub"
            issuer(data, release)
            server_port, mail_port = port(), port()
            while mail_port == server_port:
                mail_port = port()
            origin, mail = f"http://127.0.0.1:{server_port}", f"http://127.0.0.1:{mail_port}"
            proc = subprocess.Popen([sys.executable, str(SERVER / "dev_server.py"), "--state-dir", str(data),
                                     "--port", str(server_port), "--mailbox-port", str(mail_port)],
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
            try:
                for _ in range(160):
                    if proc.poll() is not None:
                        self.fail("Loopback server failed to start")
                    try:
                        if http("GET", origin, "/_matrix/client/versions")[0] == 200:
                            break
                    except OSError:
                        pass
                    time.sleep(0.25)
                else:
                    self.fail("Loopback server did not start")
                mailbox_key = private_read(data / "mailbox-key")
                sessions = []
                for name in ("pilot", "ordinary"):
                    email = name + "@example.test"
                    base = "/_synapse/client/vellivex/email/"
                    status, challenge = http("POST", origin, base + "request", {"email":email})
                    self.assertEqual(status, 200)
                    status, letter = http("GET", mail, "/" + challenge["challenge_id"], bearer=mailbox_key)
                    self.assertEqual(status, 200)
                    status, proof = http("POST", origin, base + "verify", {**challenge, "code":letter["code"]})
                    self.assertEqual(status, 200)
                    status, session = http("POST", origin, "/_matrix/client/v3/login",
                                           {"type":"m.login.token", "token":proof["login_token"]})
                    self.assertEqual(status, 200)
                    sessions.append(session)
                pilot, ordinary = sessions
                path = "/_synapse/client/vellivex/hardened/"
                self.assertEqual(http("POST", origin, path + "status", {})[0], 401)
                event_probe = Request(origin + path + "stripe-events", data=b"{}",
                                      headers={"Content-Type": "application/json"})
                with self.assertRaises(HTTPError) as unavailable:
                    urlopen(event_probe, timeout=5)
                with unavailable.exception as response:
                    self.assertEqual(response.code, 503)
                    self.assertEqual(json.load(response)["error"], "Billing events are disabled.")
                lookup = lambda op, session: http("POST", origin, path + op, {}, session["access_token"])
                self.assertEqual(lookup("status", pilot), (200, {"state":"unavailable"}))
                frozen = state / "approved.json"
                user = pilot["user_id"]
                with closing(sqlite3.connect(data / "homeserver.sqlite")) as db:
                    registered = db.execute("SELECT creation_ts FROM users WHERE name=?", (user,)).fetchone()[0]
                atomic_write(frozen,json.dumps({"accounts":[{"user_id":user,"creation_ts":registered}]}))
                digest = hashlib.sha256(frozen.read_bytes()).hexdigest()
                stack = SimpleNamespace(state=state, meta={"domain":"vellivex-dev.local"})
                def active(_, supplied):
                    self.assertEqual(supplied,[(user,registered)])
                    with closing(sqlite3.connect(data / "homeserver.sqlite")) as db:
                        return set(db.execute("SELECT name,creation_ts FROM users WHERE name=? AND deactivated=0 "
                                              "AND admin=0 AND is_guest=0 AND appservice_id IS NULL AND user_type IS NULL", (user,)))
                with patch.object(operator, "active_pairs", side_effect=active):
                    self.assertEqual(operator.membership(stack, frozen, digest, 1, release, "grant-current"),1)
                status, actual = lookup("status", pilot)
                self.assertEqual((status, actual["state"], actual["complimentary"]), (200, "active", True))
                key = private_key(private_read(data / "hardened-issuer.pem").encode())
                _, owner, issued, end = claims(actual["entitlement"],key)
                self.assertEqual((owner,int(end)-int(issued)), (user,28*86400))
                self.assertNotIn("can_manage", actual)
                # Exercise the authenticated native tools handoff on real, isolated Synapse sessions.
                web = {"email": "pilot@example.test", "flow": "A" * 43, "browser": "B" * 42 + "A",
                       "audience": "https://www.vellivex.com", "path": "/apps/mail"}
                grant_path = path + "web-access"
                self.assertEqual(http("POST", origin, grant_path, web)[0], 401)
                self.assertEqual(http("POST", origin, grant_path, {**web, "email": "other@example.test"},
                                      pilot["access_token"])[0], 403)
                self.assertEqual(http("POST", origin, grant_path, {**web, "email":"ordinary@example.test"},
                                      ordinary["access_token"])[0], 403)
                code, result = http("POST", origin, grant_path, web, pilot["access_token"])
                self.assertEqual(code, 200)
                tag, payload, signature = result["proof"].split(".")
                self.assertEqual(tag, "VXTOOLS1")
                raw = base64.urlsafe_b64decode(signature + "==")
                r, sig_s = int.from_bytes(raw[:32], "big"), int.from_bytes(raw[32:], "big")
                key.public_key().verify(encode_dss_signature(r, sig_s), (tag + "." + payload).encode("ascii"),
                                        ec.ECDSA(hashes.SHA256()))
                claims_body = json.loads(base64.urlsafe_b64decode(payload + "==="))
                self.assertEqual((claims_body["email"], claims_body["sub"], claims_body["flow"]),
                                 (web["email"], user, web["flow"]))
                self.assertEqual(claims_body["exp"] - claims_body["iat"], 60)
                self.assertEqual(lookup("status", ordinary), (200, {"state":"unavailable"}))
                self.assertEqual(lookup("portal", pilot), (200, {"state":"unavailable"}))
                self.assertEqual(lookup("checkout",pilot)[1]["state"],"active")
            finally:
                if proc.poll() is None:
                    os.killpg(proc.pid, signal.SIGTERM)
                proc.wait(timeout=15)
