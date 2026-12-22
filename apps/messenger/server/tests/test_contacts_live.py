# SPDX-License-Identifier: GPL-3.0-or-later
"""Use two local synthetic accounts with genuine Synapse device sessions."""
from pathlib import Path
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import unittest

from smoke import http

BASE = "/_synapse/client/vellivex/contacts/"
MX = "/_matrix/client/v3/"


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class ContactIntegration(unittest.TestCase):
    def test_names_and_private_links_are_independent_of_matrix_rooms(self):
        server, mail = port(), port()
        while mail == server:
            mail = port()
        self.origin = f"http://127.0.0.1:{server}"
        self.mailbox = f"http://127.0.0.1:{mail}"
        with TemporaryDirectory() as directory:
            process = subprocess.Popen([sys.executable, str(Path(__file__).resolve().parents[1] / "dev_server.py"),
                                        "--state-dir", directory, "--port", str(server), "--mailbox-port", str(mail)],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                for _ in range(160):
                    self.assertIsNone(process.poll())
                    try:
                        if http("GET", self.origin, "/_matrix/client/versions")[0] == 200:
                            break
                    except OSError:
                        pass
                    time.sleep(.25)
                else:
                    self.fail("Loopback Synapse did not start")
                self.exercise((Path(directory) / "mailbox-key").read_text().strip())
            finally:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=30)

    def exercise(self, mailbox_key):
        def login(email):
            prefix = "/_synapse/client/vellivex/email/"
            status, challenge = http("POST", self.origin, prefix + "request", {"email": email})
            self.assertEqual(status, 200)
            status, mail = http("GET", self.mailbox, "/" + challenge["challenge_id"], bearer=mailbox_key)
            self.assertEqual(status, 200)
            status, proof = http("POST", self.origin, prefix + "verify", {**challenge, "code": mail["code"]})
            self.assertEqual(status, 200)
            status, session = http("POST", self.origin, MX + "login", {"type": "m.login.token",
                                                                       "token": proof["login_token"]})
            self.assertEqual(status, 200)
            return session

        def post(account, path, status=200, **fields):
            code, response = http("POST", self.origin, BASE + path, fields, account["access_token"])
            self.assertEqual(code, status, path)
            return response

        alice = login("first-contact@example.test")
        bob = login("second-contact@example.test")
        self.assertEqual(http("POST", self.origin, BASE + "self", {})[0], 401)
        self.assertNotEqual(http("GET", self.origin, BASE + "resolve", bearer=alice["access_token"])[0], 200)
        self.assertEqual(post(alice, "self"), {"user_id": alice["user_id"], "link_active": False,
                                               "username": None, "revision": 0})
        post(alice, "username", username="Blue_Name", revision=0)
        post(bob, "username", status=409, username="BLUE_NAME", revision=0)
        target = {"user_id": alice["user_id"]}
        self.assertEqual(post(bob, "resolve", username="blue_NAME"), target)
        before = post(alice, "link", action="reset", revision=1)["token"]
        self.assertEqual(post(bob, "resolve", token=before), target)
        # A direct room continues to use the same opaque account ID across all edits.
        status, created = http("POST", self.origin, MX + "createRoom",
                               {"is_direct": True, "invite": [bob["user_id"]]}, alice["access_token"])
        self.assertEqual(status, 200)
        room = created["room_id"]
        self.assertEqual(http("POST", self.origin, MX + "join/" + room, {}, bob["access_token"])[0], 200)
        post(alice, "username", username="Next_Handle", revision=2)
        post(bob, "resolve", status=404, username="blue_name")
        self.assertEqual(post(bob, "resolve", token=before), target)
        after = post(alice, "link", action="reset", revision=3)["token"]
        post(bob, "resolve", status=404, token=before)
        self.assertEqual(post(bob, "resolve", token=after), target)
        post(alice, "link", action="revoke", revision=4)
        post(bob, "resolve", status=404, token=after)
        self.assertEqual(post(bob, "resolve", username="next_handle"), target)
        post(alice, "username", username=None, revision=5)
        post(bob, "resolve", status=404, username="next_handle")
        for account in (alice, bob):
            code, data = http("GET", self.origin, MX + "joined_rooms", bearer=account["access_token"])
            self.assertEqual(code, 200)
            self.assertIn(room, data["joined_rooms"])
        self.assertEqual(http("POST", self.origin, MX + "logout", {}, bob["access_token"])[0], 200)
        post(bob, "self", status=401)


if __name__ == "__main__":
    unittest.main()
