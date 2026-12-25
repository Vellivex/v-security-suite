# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline functional checks for the private mailbox, expiry, access control and auth bridge."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager, redirect_stderr
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import secrets
import socket
import tempfile
import threading
import unittest
from unittest.mock import patch

import vellivex_sealed as service


def provision():
    key = secrets.token_bytes(32)
    return {"mailbox": service.encoded(hashlib.sha256(key).digest()), "read": service.encoded(key),
            "access": secrets.token_urlsafe(32)}


def credentials(box):
    return {"mailbox": box["mailbox"], "read": box["read"]}


def delivery(box, size=100):
    return {"mailbox": box["mailbox"], "access": box["access"],
            "id": secrets.token_urlsafe(16), "data": secrets.token_urlsafe(size)}


@contextmanager
def running(listener):
    with listener:
        thread = threading.Thread(target=listener.serve_forever, args=(0.05,))
        thread.start()
        try:
            yield listener
        finally:
            listener.shutdown()
            thread.join()


class Base(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name).resolve()
        self.now = 12345678
        self.user = "@vx_" + secrets.token_hex(16) + ":example.test"
        self.device = "DEVICE_" + secrets.token_hex(8)
        self.box = provision()
        self.owner = credentials(self.box)
        self.entry = delivery(self.box)
        self.store = service.Mailboxes.init(self.path)
        self.store.now = lambda: self.now
        self.act("provision", self.box)

    def act(self, operation, body, user=None, device=None):
        return self.store.execute(operation, body, user or self.user, device or self.device)

    def put(self, body):
        return self.store.execute("send", body)

    def poll(self):
        return self.act("poll", self.owner)

    def ack(self, *items):
        return self.act("ack", dict(self.owner, ids=[item["id"] for item in items]))

    def refuses(self, status, call, *args):
        with self.assertRaises(service.Refused) as failure:
            call(*args)
        self.assertEqual(failure.exception.status, status)


class Mailbox(Base):
    def test_only_owner_device_with_private_secret_can_read_or_delete(self):
        self.refuses(401, self.store.execute, "poll", self.owner)
        self.refuses(400, self.act, "send", self.entry)
        self.refuses(404, self.put, dict(self.entry, access=secrets.token_urlsafe(32)))
        self.refuses(404, self.put, delivery(provision()))
        self.refuses(409, self.act, "provision", dict(self.box, access=secrets.token_urlsafe(32)))
        self.refuses(409, self.act, "provision", self.box, self.user, "ALT")
        self.assertEqual(self.act("provision", self.box), {"ok": True})
        self.put(self.entry)
        for op in ("poll", "ack", "revoke"):
            body = dict(self.owner, ids=[self.entry["id"]]) if op == "ack" else self.owner
            self.refuses(404, self.act, op, body, "another")
            self.refuses(404, self.act, op, body, self.user, "ALT")
            self.refuses(404, self.act, op, dict(body, read=self.box["access"]))
        self.assertEqual(self.poll()["messages"][0]["data"], self.entry["data"])
        self.act("revoke", self.owner)
        self.assertEqual(self.act("revoke", self.owner), {"ok": True})
        self.refuses(404, self.put, self.entry)
        self.refuses(409, self.act, "provision", self.box)
        self.refuses(404, self.poll)

    def test_auth_fields_remain_private_and_acked_bytes_removed(self):
        self.put(self.entry)
        raw = self.store.path.read_bytes()
        for value in [*self.box.values(), self.user, self.device]:
            self.assertNotIn(value.encode(), raw)
        for value in self.box.values():
            self.assertNotIn(service.decoded(value), raw)
        encrypted = service.decoded(self.entry["data"], 32, 1024)
        self.assertIn(encrypted, raw)
        self.ack(self.entry)
        self.assertNotIn(encrypted, self.store.path.read_bytes())
        self.assertEqual(self.store.path.stat().st_mode & 0o777, 0o600)
        self.assertEqual((self.path / service.SECRET_NAME).stat().st_mode & 0o777, 0o600)

    def test_expiry_and_tombstones_with_disconnected_clients(self):
        self.put(self.entry)
        self.now += service.LIFETIME - 1
        self.assertEqual(len(self.poll()["messages"]), 1)
        self.now += 1
        self.assertEqual(self.poll(), {"messages": [], "more": False})
        self.put(self.entry)
        self.act("revoke", self.owner)
        with self.store.transaction() as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM boxes").fetchone()[0], 0)
            self.assertEqual(db.execute("SELECT COUNT(*) FROM packets").fetchone()[0], 0)
            self.assertEqual(db.execute("SELECT COUNT(*) FROM retired").fetchone()[0], 1)
        self.now += service.LIFETIME
        self.store.expire()
        with self.store.transaction() as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM retired").fetchone()[0], 0)
        newer = provision()
        self.act("provision", newer)
        self.now += service.INACTIVE
        self.store.expire()
        self.refuses(404, self.put, delivery(newer))

    def test_canonical_encodings_lengths_and_exact_field_sets(self):
        wrong = self.entry["id"]
        alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        alias = wrong[:-1] + alphabet[alphabet.index(wrong[-1]) + 1]
        for invalid in (dict(self.entry, extra="hidden"), dict(self.entry, user_id=self.user),
                        dict(self.entry, data=secrets.token_urlsafe(31)),
                        dict(self.entry, data=secrets.token_urlsafe(service.ENVELOPE_BYTES + 1)),
                        dict(self.entry, access=self.box["read"]), dict(self.entry, access=self.box["mailbox"]),
                        dict(self.entry, id=alias), dict(self.entry, id=wrong + "=="),
                        dict(self.entry, id=None), dict(self.entry, mailbox=[])):
            self.refuses(400, self.put, invalid)
        self.refuses(400, self.ack)
        self.refuses(400, self.ack, self.entry, self.entry)
        self.refuses(400, self.ack, *(delivery(self.box) for _ in range(33)))
        self.assertFalse(self.poll()["messages"])

    def test_delivery_is_fifo_and_retries_never_reinsert_after_ack(self):
        messages = [delivery(self.box) for _ in range(10)]
        for entry in messages:
            self.put(entry)
        self.put(messages[0])
        self.refuses(409, self.put, dict(messages[0], data=messages[1]["data"]))
        batch = self.poll()
        self.assertTrue(batch["more"])
        self.assertEqual([e["id"] for e in batch["messages"]], [m["id"] for m in messages[:8]])
        self.assertEqual(self.poll(), batch)
        self.ack(*messages[:8])
        self.ack(*messages[:8])
        self.put(messages[0])
        self.refuses(409, self.put, dict(messages[0], data=messages[2]["data"]))
        final = self.poll()
        self.assertFalse(final["more"])
        self.assertEqual([e["id"] for e in final["messages"]], [m["id"] for m in messages[8:]])

    def test_large_bodies_are_paginated_before_reply(self):
        for _ in range(2):
            self.put(delivery(self.box, service.ENVELOPE_BYTES))
        result = self.poll()
        self.assertTrue(result["more"])
        self.assertEqual(len(result["messages"]), 1)
        self.assertLess(len(json.dumps(result)), service.MAX_RESPONSE_BYTES)

    def test_receipts_limits_and_recovery_after_expiry(self):
        with patch.multiple(service, OWNER_BOXES=2, TOTAL_BOXES=3, OWNER_RECORDS=2, TOTAL_RECORDS=3):
            another = provision()
            self.act("provision", another)
            self.refuses(429, self.act, "provision", provision())
            external = provision()
            self.act("provision", external, "unrelated")
            self.refuses(429, self.act, "provision", provision(), "unrelated")
            self.put(self.entry)
            self.ack(self.entry)
            self.put(delivery(another))
            self.refuses(429, self.put, delivery(self.box))
            self.put(delivery(external))
            self.refuses(429, self.put, delivery(external))
            self.now += service.LIFETIME
            self.put(delivery(self.box))

    def test_quotas_are_combined_across_mailboxes(self):
        another, external = provision(), provision()
        self.act("provision", another)
        self.act("provision", external, "another-account")
        with patch.multiple(service, BOX_ITEMS=1, OWNER_BYTES=200, TOTAL_BYTES=250):
            self.put(self.entry)
            self.refuses(429, self.put, delivery(self.box, 32))
            self.refuses(429, self.put, delivery(another, 101))
            self.put(delivery(another, 100))
            self.refuses(429, self.put, delivery(external, 51))
            self.put(delivery(external, 50))
            self.ack(self.entry)
            self.put(delivery(self.box))

    def test_concurrent_insert_ack_and_revoke(self):
        def store_one(entry):
            try:
                self.put(entry)
                return 200
            except service.Refused as error:
                return error.status
        with ThreadPoolExecutor(max_workers=8) as pool:
            self.assertEqual(list(pool.map(store_one, [self.entry] * 32)), [200] * 32)
            self.assertEqual(len(self.poll()["messages"]), 1)
            self.ack(self.entry)
            with patch.object(service, "BOX_ITEMS", 8):
                outcomes = list(pool.map(store_one, [delivery(self.box) for _ in range(32)]))
                self.assertEqual(outcomes.count(200), 8)
                self.assertEqual(outcomes.count(429), 24)
            pending = [pool.submit(store_one, delivery(self.box)) for _ in range(12)]
            self.act("revoke", self.owner)
            self.assertTrue(all(future.result() in (200, 404) for future in pending))
        with self.store.transaction() as db:
            self.assertFalse(db.execute("SELECT seq FROM packets").fetchall())

    def test_restart_keeps_only_verified_current_store(self):
        self.put(self.entry)
        self.store = service.Mailboxes(self.path, now=lambda: self.now)
        self.assertEqual(len(self.poll()["messages"]), 1)
        with self.assertRaises(ValueError):
            service.Mailboxes.init(self.path)
        secret = self.path / service.SECRET_NAME
        secret.write_bytes(secrets.token_bytes(32))
        with self.assertRaises(ValueError):
            service.Mailboxes(self.path)
        secret.chmod(0o644)
        with self.assertRaises(ValueError):
            service.Mailboxes(self.path)
        secret.unlink()
        secret.symlink_to(self.store.path)
        with self.assertRaises(ValueError):
            service.Mailboxes(self.path)

    def test_budget_reset_without_address_or_token_retention(self):
        budget = service.Window(3, 2, lambda: self.now)
        budget.take("one")
        budget.take("one")
        self.refuses(429, budget.take, "one")
        budget.take("two")
        self.refuses(429, budget.take, "three")
        self.now += 60
        budget.take("three")
        self.assertEqual(budget.owners, {"three": 1})

    def test_idle_server_releases_expired_account_digests_without_resetting_live_limits(self):
        server = object.__new__(service.Server)
        server.app = service.Application(self.store, None)
        server.next_budget_expiry = self.now + 1
        server.next_expiry = self.now + 60
        digest = self.store.digest(b"account-limit", self.user.encode())
        for budget in server.app.owners.values():
            budget.now = lambda: self.now
            budget.expire()
        early, late = server.app.owners["publish"], server.app.owners["poll"]
        for _ in range(early.per_owner):
            early.take(digest)
        with patch.object(service.time, "monotonic", side_effect=lambda: self.now), patch.object(
                self.store, "expire") as purge:
            self.now += 59
            late.take(digest)
            server.service_actions()
            self.refuses(429, early.take, digest)
            purge.assert_not_called()
            self.now += 1
            server.service_actions()
            self.assertEqual(early.owners, {})
            self.assertEqual(late.owners, {digest: 1})
            self.now += 59
            server.service_actions()
            self.assertEqual(late.owners, {})
            purge.assert_called_once_with()
            early.take(digest)
            self.assertEqual(early.owners, {digest: 1})


class Endpoints(Base):
    @staticmethod
    def request(server, path, body=None, token=None, expected=200, extra=(), method="POST"):
        with closing(http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=10)) as client:
            client.putrequest(method, path)
            raw = b"" if body is None else (body if type(body) is bytes else json.dumps(body).encode())
            if token:
                client.putheader("Authorization", "Bearer " + token)
            client.putheader("Content-Type", "application/json; charset=UTF-8")
            client.putheader("Content-Length", str(len(raw)))
            for name, value in extra:
                client.putheader(name, value)
            client.endheaders(raw)
            with client.getresponse() as response:
                if response.status != expected or "no-store" not in response.getheader("Cache-Control"):
                    raise AssertionError("Unexpected HTTP status or cache behaviour: " + str(response.status))
                return json.loads(response.read())

    def test_loopback_self_test(self):
        service.self_test(unix=False)

    def test_body_header_malformed_requests_never_log_or_echo_secrets(self):
        output = io.StringIO()
        token = secrets.token_urlsafe(32)
        app = service.Application(self.store, None)
        path = service.SEALED + "send"
        with redirect_stderr(output), running(service.Server(app, 0)) as listener:
            def deny(status, **kwargs):
                options = {"path": path, "body": self.entry, "expected": status, **kwargs}
                reply = self.request(listener, **options)
                self.assertEqual(set(reply), {"errcode", "error"})
                for value in (*self.entry.values(), token):
                    self.assertNotIn(value, str(reply))

            for name, value in [("Cookie", "session=" + token), ("Proxy-Authorization", token),
                                ("Transfer-Encoding", "chunked"), ("Content-Length", "20"),
                                ("Content-Type", "application/json"), ("Content-Encoding", "gzip")]:
                deny(400, extra=[(name, value)])
            deny(400, token=token)
            deny(400, body=b'{"x":1,"x":2}')
            deny(400, body=b'{"data":NaN}')
            deny(400, body=b"\xfe\xff")
            deny(400, body=[])
            deny(400, body={**self.entry, "sender": self.user})
            deny(413, body=b"x" * (service.MAX_REQUEST_BYTES + 1))
            deny(404, path=path + "?access=" + token)
            deny(404, path=path + "/")
            deny(404, path=path, method="GET")
            deny(401, path=service.SEALED + "poll", body=self.owner)
            deny(404, path=service.TRANSPARENCY + "log", body={})
            app.incoming["send"] = service.Window(1)
            self.assertEqual(self.request(listener, path, self.entry), {"ok": True})
            deny(429)
        self.assertEqual(output.getvalue(), "")

    def test_auth_pinned_to_local_matrix_and_self_only_key_query(self):
        for host in ("example.test", "127.0.0.2", "127.0.0.1:8008", "https://example.test"):
            with self.assertRaises(ValueError):
                service.Matrix("example.test", 8008, host)
        for bad in ("example.test/foo", "example.test\r\nX: y", "example:8008", "a..test"):
            with self.assertRaises(ValueError):
                service.Matrix(bad, 8008)
        owner = self.user
        valid = {"user_id": owner, "device_id": self.device, "is_guest": False}
        requests = []
        replies = [(200, valid)]
        token = secrets.token_urlsafe(32)

        class Peer(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_GET(self):
                payload = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                requests.append((self.path, self.headers["Host"], self.headers["CF-Connecting-IP"],
                                 self.headers.get("Authorization") == "Bearer " + token,
                                 self.headers.get("X-Forwarded-For"), json.loads(payload) if payload else None))
                status, body = replies[-1]
                data = json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                if status == 302:
                    self.send_header("Location", "/test-redirect")
                self.end_headers()
                self.wfile.write(data)

            do_POST = do_GET

        class Directory:
            def execute(self, op, user, device, key_query):
                if op == "log" and user is None and key_query is None:
                    return 200, {"entries": 0}
                if op == "publish":
                    key_query()
                return 200, {"op": op}

        with running(ThreadingHTTPServer(("127.0.0.1", 0), Peer)) as upstream:
            matrix = service.Matrix("example.test", upstream.server_port)
            app = service.Application(self.store, matrix, Directory())
            with running(service.Server(app, 0)) as listener:
                log, publish, revoke = [service.TRANSPARENCY + key for key in ("log", "publish", "revoke")]
                self.assertEqual(self.request(listener, log, {}), {"entries": 0})
                self.request(listener, log, {}, token, expected=400)
                self.request(listener, publish, {}, expected=401)
                self.request(listener, service.SEALED + "send", self.entry)
                self.assertFalse(requests)
                self.request(listener, publish, {}, token,
                             extra=[("CF-Connecting-IP", "192.0.2.1"), ("X-Forwarded-For", "192.0.2.2")])
                self.assertEqual(requests, [
                    (service.WHOAMI, "example.test", "127.0.0.1", True, None, None),
                    (service.KEYS, "example.test", "127.0.0.1", True, None,
                     {"device_keys": {owner: []}, "timeout": 5000}),
                ])
                self.assertEqual(self.request(listener, revoke, {}, token), {"op": "revoke"})
                self.request(listener, publish, {"user": "other"}, token, expected=400)
                self.assertEqual(sum(req[0] == service.KEYS for req in requests), 1)
                for fields in (dict(valid, is_guest=True), dict(valid, device_id=None),
                               dict(valid, user_id=owner + ".invalid"), dict(valid, user_id="@x:example.test"),
                               {"device_id": "X", "user_id": owner}):
                    replies.append((200, fields))
                    self.request(listener, publish, {}, token, expected=403)
                for code, wanted in [(401, 401), (403, 403), (429, 429), (302, 503), (500, 503)]:
                    replies.append((code, {}))
                    self.request(listener, service.SEALED + "poll", self.owner, token, expected=wanted)
                self.assertFalse(any(req[0] == "/test-redirect" for req in requests))
                replies.append((200, dict(valid, padding="x" * 4096)))
                self.request(listener, publish, {}, token, expected=503)

    def test_unix_socket_is_private_and_does_not_replace_files_or_running_services(self):
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM):
                pass
        except PermissionError:
            self.skipTest("Runner denies Unix sockets; --self-test on the target system is mandatory.")
        app = service.Application(self.store, None)
        path = self.path / "service.sock"
        path.write_bytes(b"keep")
        with self.assertRaises(ValueError):
            service.UnixServer(app, path)
        self.assertEqual(path.read_bytes(), b"keep")
        path.unlink()
        with running(service.UnixServer(app, path)):
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(ValueError):
                service.UnixServer(app, path)
        self.assertFalse(path.exists())
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as stale:
            stale.bind(str(path))
            path.chmod(0o600)
        with service.UnixServer(app, path):
            self.assertTrue(path.is_socket())
        self.assertFalse(path.exists())
        service.self_test()


if __name__ == "__main__":
    unittest.main()
