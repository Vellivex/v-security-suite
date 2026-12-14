# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify local recovery on disposable accounts at the first ready response."""

from contextlib import contextmanager, closing
import json
from pathlib import Path
import secrets
import shutil
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from urllib.request import Request, urlopen
import unittest

from smoke import http
from test_call_relay_live import port
from vellivex_email_state import EmailState

SERVER = Path(__file__).resolve().parents[1]
EMAIL = "/_synapse/client/vellivex/email/"
MATRIX = "/_matrix/client/v3/"


class ClosureRestoreIntegration(unittest.TestCase):
    @staticmethod
    def ledger(directory):
        return EmailState(directory / "email.sqlite", bytes.fromhex((directory / "otp-secret").read_text()),
                          bytes.fromhex((directory / "identity-secret").read_text()))

    @contextmanager
    def running(self, directory):
        api_port, mail_port = port(), port()
        while mail_port == api_port:
            mail_port = port()
        origin = f"http://127.0.0.1:{api_port}"
        with (directory / "fixture.log").open("a") as log:
            child = subprocess.Popen([sys.executable, str(SERVER / "dev_server.py"), "--state-dir", str(directory),
                                      "--port", str(api_port), "--mailbox-port", str(mail_port),
                                      "--ultra-erasure-test-account", "closed@example.test"], stdout=log, stderr=log)
            try:
                for _ in range(200):
                    self.assertIsNone(child.poll(), "The disposable Messenger server stopped before readiness")
                    try:
                        if http("GET", origin, "/_matrix/client/versions")[0] == 200:
                            break
                    except OSError:
                        pass
                    time.sleep(.1)
                else:
                    self.fail("Timed out waiting for Messenger readiness")
                yield origin, f"http://127.0.0.1:{mail_port}"
            finally:
                child.terminate()
                try:
                    child.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()

    def sign_in(self, origin, mailbox, mailbox_key, email, device):
        status, challenge = http("POST", origin, EMAIL + "request", {"email": email})
        if status == 429:
            time.sleep(61)
            status, challenge = http("POST", origin, EMAIL + "request", {"email": email})
        self.assertEqual(status, 200)
        status, mail = http("GET", mailbox, "/" + challenge["challenge_id"], bearer=mailbox_key)
        self.assertEqual(status, 200)
        status, verified = http("POST", origin, EMAIL + "verify", {**challenge, "code": mail["code"]})
        self.assertEqual(status, 200)
        status, user = http("POST", origin, MATRIX + "login",
                            {"type": "m.login.token", "token": verified["login_token"], "device_id": device})
        self.assertEqual(status, 200)
        return user

    def test_later_closure_is_applied_before_first_ready_response(self):
        with TemporaryDirectory() as tmp:
            snapshot, recovered = Path(tmp) / "source", Path(tmp) / "recovered"
            snapshot.mkdir(mode=0o700)
            with self.running(snapshot) as (origin, mailbox):
                key = (snapshot / "mailbox-key").read_text().strip()
                owner = self.sign_in(origin, mailbox, key, "closed@example.test", "PRIMARY")
                peer = self.sign_in(origin, mailbox, key, "peer@example.test", "PEER")
                self.sign_in(origin, mailbox, key, "closed@example.test", "LINKED")
                media = []
                for account in (owner, peer):
                    request = Request(origin + "/_matrix/media/v3/upload", data=secrets.token_bytes(64),
                                      headers={"Authorization": "Bearer " + account["access_token"],
                                               "Content-Type": "application/octet-stream"})
                    with urlopen(request, timeout=5) as response:
                        media.append(json.load(response)["content_uri"].rsplit("/", 1)[1])
            shutil.copytree(snapshot, recovered)
            with self.running(snapshot) as (origin, mailbox):
                route = "/_synapse/client/vellivex/erasure/"
                request = {"email": "closed@example.test", "action": "close_with_uploads"}
                token = owner["access_token"]
                status, challenge = http("POST", origin, route + "request", request, token)
                if status == 429:
                    time.sleep(61)
                    status, challenge = http("POST", origin, route + "request", request, token)
                self.assertEqual(status, 200)
                status, mail = http("GET", mailbox, "/" + challenge["challenge_id"], bearer=key)
                self.assertEqual(status, 200)
                confirmation = {**challenge, "code": mail["code"], "action": request["action"],
                                "credential": secrets.token_urlsafe(32)}
                self.assertEqual(http("POST", origin, route + "confirm", confirmation, token)[0], 200)
                later_receipts = self.ledger(snapshot).export_closures()
                self.assertEqual(len(later_receipts), 1)
                self.assertEqual(later_receipts[0][2:], ["complete", "", "uploads-v1"])
            matrix_db = recovered / "homeserver.sqlite"

            def counts():
                result = []
                with closing(sqlite3.connect(matrix_db)) as db:
                    for account in (owner, peer):
                        counts_by_table = []
                        for table in ("access_tokens", "devices", "local_media_repository"):
                            count, = db.execute("SELECT count(*) FROM " + table + " WHERE user_id=?",
                                                (account["user_id"],)).fetchone()
                            counts_by_table.append(count)
                        result.append(tuple(counts_by_table))
                return tuple(result)

            self.assertEqual(counts(), ((2, 2, 1), (1, 1, 1)))

            def media_path(media_id):
                return recovered / "media" / "local_content" / media_id[:2] / media_id[2:4] / media_id[4:]

            owner_file, peer_file = map(media_path, media)
            self.assertTrue(owner_file.is_file())
            peer_bytes = peer_file.read_bytes()
            state = self.ledger(recovered)
            localpart = state.localpart_for("closed@example.test")
            state.import_closures(later_receipts)
            with self.running(recovered) as (origin, _):
                self.assertEqual(counts(), ((0, 0, 0), (1, 1, 1)))
                self.assertFalse(owner_file.exists())
                self.assertEqual(peer_file.read_bytes(), peer_bytes)
                self.assertEqual(state.restored_closures(), [])
                self.assertEqual(state.erasure_status(localpart), "complete")
                self.assertEqual(http("GET", origin, MATRIX + "account/whoami", bearer=peer["access_token"])[0], 200)
