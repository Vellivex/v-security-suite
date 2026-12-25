# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline tests using disposable directories and fictional cross-signing identities."""
import concurrent.futures
from contextlib import closing, contextmanager
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import time
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import vellivex_transparency as kt
import vellivex_witness as w

SERVER = "directory.test"
NAME = kt.origin(SERVER)
NOW = 1_900_000_000
URI = "https://monitor.test/w1/add-checkpoint"


def user(index):
    return f"@vx_{index:032x}:{SERVER}"


def master(uid, key):
    raw = kt.b64(key).rstrip("=")
    return {"master_keys": {uid: {"user_id": uid, "usage": ["master"], "keys": {"ed25519:" + raw: raw}}},
            "device_keys": {}, "failures": {}}


def fresh():
    return kt.public(kt.Ed25519PrivateKey.generate())


def output(leaves, private):
    return {"checkpoint": kt.sign_note(NAME, private, leaves), "leaves": kt.b64(b"".join(leaves))}


class DirectoryTest(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, {"VELLIVEX_KT_WITNESS": ""})
        env.start()
        self.addCleanup(env.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name).resolve()
        self.host = self.folder / "host"
        self.host.mkdir(mode=0o700)
        self.independent = self.folder / "monitor"
        self.independent.mkdir(mode=0o700)
        self.op = kt.Directory.init(self.host, SERVER)
        self.log = kt.Directory(self.host, SERVER)

    def add(self, index, key):
        code, result = self.log.execute("publish", user(index), "DEVICE", lambda: master(user(index), key))
        self.assertEqual(200, code)
        return result

    def revoke(self, index):
        code, result = self.log.execute("revoke", user(index), "DEVICE", None)
        self.assertEqual(200, code)
        return result

    def configure(self):
        self.witness = w.init_monitor(self.independent, self.op, "witness.test/key")
        os.environ["VELLIVEX_KT_WITNESS"] = self.witness
        self.log = kt.Directory(self.host, SERVER)
        self.key = kt.load_key(self.independent / "monitor/witness.key")

    def inspect_root(self, data):
        return kt.unpack(data, self.op)

    def test_local_initialization_without_existing_keys(self):
        kt.self_test()
        self.assertEqual(kt.parse_key(self.op, 1)[0], NAME)
        self.assertRaises(FileExistsError, kt.Directory.init, self.host, SERVER)
        self.assertRaises(ValueError, kt.Directory, self.host, "other.test")
        self.assertEqual([], self.inspect_root(self.log.snapshot()))
        self.assertRaises(ValueError, kt.Directory.init, self.host, "unauthorized.invalid")

    def test_permissions_corruption_and_absent_database_fail_closed(self):
        key_file = self.log.folder / "operator.key"
        key_file.chmod(0o640)
        self.assertRaises(ValueError, kt.Directory, self.host, SERVER)
        key_file.chmod(0o600)
        self.add(1, fresh())
        with kt.transaction(self.log.path, True) as db:
            db.execute("DELETE FROM history")
        self.assertRaises(ValueError, self.log.snapshot)
        self.log.path.unlink()
        self.assertRaises(FileNotFoundError, self.log.snapshot)
        self.assertFalse(self.log.path.exists())

    def test_master_validation_and_owner_binding(self):
        key = fresh()
        samples = [None, {}, master(user(2), key), master(user(1), kt.ZERO), master(user(1), key[:20])]
        for field, value in (("user_id", user(2)), ("usage", ["self_signing"]), ("keys", {"ed25519:wrong": kt.b64(key)})):
            sample = master(user(1), key)
            sample["master_keys"][user(1)][field] = value
            samples.append(sample)
        samples.append({**master(user(1), key), "failures": {"other.test": {}}})
        for sample in samples:
            self.assertEqual(409, self.log.execute("publish", user(1), "DEVICE", lambda: sample)[0])
        for uid in ("@test:directory.test", user(1) + ".test", user(1).upper(), "@vx_aaa:directory.test"):
            self.assertRaises(ValueError, self.log.execute, "publish", uid, "A", lambda: master(uid, key))
        self.assertRaises(ValueError, self.log.execute, "log", user(1), None, None)
        self.assertEqual(409, self.log.execute("revoke", user(1), "A", None)[0])
        self.assertEqual([], self.inspect_root(self.log.snapshot()))

    def test_rotation_revoke_rejoin_and_private_commitments(self):
        first, second = fresh(), fresh()
        original = self.add(1, first)
        self.assertEqual(original, self.add(1, first))
        rotated = self.add(1, second)
        revoked = self.revoke(1)
        self.assertEqual(revoked, self.revoke(1))
        restored = self.add(1, first)
        leaves = self.inspect_root(restored)
        self.assertEqual(4, len(leaves))
        for index, data in enumerate([original, rotated, revoked, restored], 1):
            self.assertEqual(leaves[:index], self.inspect_root(data))
            kt.verify_note(data["checkpoint"], self.op, leaves, historical=True)
        self.assertEqual(leaves[0], leaves[-1])
        self.assertEqual(leaves[2][33:], kt.ZERO)
        since = kt.Directory(self.host, SERVER)
        self.assertEqual((200, restored), since.execute("log", None, None, None))
        for private in (user(1).encode(), first, second, kt.b64(first).encode(), kt.b64(second).encode()):
            self.assertNotIn(private, self.log.path.read_bytes())
            self.assertNotIn(private, b"".join(leaves))
        self.assertLess(len(json.dumps(restored)), kt.MAX_RESPONSE)

    def test_capacity_reserves_withdrawals(self):
        with patch.object(kt, "MAX_LEAVES", 4):
            self.add(1, fresh())
            self.add(2, fresh())
            for index in (1, 3):
                self.assertEqual(429, self.log.execute("publish", user(index), "X", lambda: master(user(index), fresh()))[0])
            self.revoke(1)
            final = self.revoke(2)
            self.assertEqual(4, len(self.inspect_root(final)))

    def test_account_change_limit_preserves_other_accounts(self):
        with patch.object(kt, "MAX_CHANGES", 3):
            self.add(1, fresh())
            self.add(1, fresh())
            self.assertEqual(429, self.log.execute("publish", user(1), "X", lambda: master(user(1), fresh()))[0])
            self.revoke(1)
            self.add(2, fresh())

    def test_reject_inflight_write_after_concurrent_revoke(self):
        first = fresh()
        self.add(1, first)
        def interrupted():
            self.revoke(1)
            return master(user(1), first)
        self.assertEqual(409, self.log.execute("publish", user(1), "X", interrupted)[0])
        self.assertEqual(2, len(self.inspect_root(self.log.snapshot())))

    def test_contended_writes_retain_the_exact_prefix(self):
        values = [fresh() for _ in range(12)]
        def worker(index):
            for _ in range(100):
                code, value = self.log.execute("publish", user(index), "X", lambda: master(user(index), values[index]))
                if code == 200:
                    return value
                self.assertEqual(409, code)
            self.fail("contention")
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as threads:
            responses = list(threads.map(worker, range(len(values))))
        leaves = self.inspect_root(self.log.snapshot())
        self.assertEqual(len(values), len(leaves))
        for result in responses:
            kt.verify_note(result["checkpoint"], self.op, leaves, historical=True)

    def test_witness_persistence_replay_and_separate_approval(self):
        self.configure()
        data = self.add(1, fresh())
        sig = w.observe(self.independent, data, NOW)
        self.assertEqual(1, w.attach(self.log, sig, NOW))
        verified = kt.Directory(self.host, SERVER).snapshot()
        kt.verify_note(verified["checkpoint"], self.op, self.inspect_root(data), self.witness, NOW)
        self.assertRaises(ValueError, w.observe, self.independent, verified, NOW - 1)
        self.assertRaises(ValueError, w.attach, self.log, sig, NOW + 86401)
        self.assertRaises(ValueError, w.attach, self.log, sig, NOW - 301)
        changed = self.add(1, fresh())
        self.assertNotIn(sig, changed["checkpoint"])
        self.assertRaises(ValueError, w.attach, self.log, sig, NOW)
        self.assertEqual(2, w.attach(self.log, w.observe(self.independent, changed, NOW + 2), NOW + 2))
        self.assertRaises(ValueError, w.observe, self.independent, data, NOW + 3)
        # A different valid view signed by the same operator cannot replace a witnessed prefix.
        other = output([b"\x01" + kt.tag_for(user(i), SERVER) + fresh() for i in (2, 3)], self.log.private)
        self.assertRaises(ValueError, w.observe, self.independent, other, NOW + 4)
        self.assertTrue(w.observe(self.independent, changed, NOW + 5).startswith("— witness.test/key "))

    def paired(self):
        self.configure()
        root = self.folder / "second-reader"
        root.mkdir(mode=0o700)
        second = w.init_monitor(root, self.op, "second.test/key", peer=self.witness)
        return root, second

    def test_public_watch_rejects_identity_reuse_reset_and_signer_directories(self):
        self.configure()
        root = self.folder / "reader"
        root.mkdir(mode=0o700)
        for pin in (kt.vkey("other.test", 4, kt.public(self.log.private)),
                    kt.vkey(NAME, 4, fresh()), self.op):
            self.assertRaises(ValueError, w.init_watch, root, self.op, pin)
        self.assertFalse(any(root.iterdir()))
        w.init_watch(root, self.op, self.witness)
        for occupied in (root, self.host, self.independent):
            self.assertRaises(ValueError, w.init_watch, occupied, self.op, self.witness)
        self.assertEqual([p.name for p in root.iterdir()], ["watch.db"])
        (root / "watch.db").chmod(0o644)
        self.assertRaises(ValueError, w.check_published, root, self.log.snapshot(), NOW)

    def test_public_watch_requires_fresh_published_witness_and_keeps_history_after_failure(self):
        self.configure()
        root = self.folder / "reader"
        root.mkdir(mode=0o700)
        w.init_watch(root, self.op, self.witness)

        def signed(snapshot, stamp, key=None):
            text = kt.body(NAME, self.inspect_root(snapshot))
            receipt = kt.sign_witness("witness.test/key", key or self.key, text, stamp)
            return dict(snapshot, checkpoint=snapshot["checkpoint"] + receipt)

        empty = signed(self.log.snapshot(), NOW)
        first = self.add(1, fresh())
        for invalid in (empty, first, signed(first, NOW, kt.Ed25519PrivateKey.generate()),
                        signed(first, NOW - kt.MAX_AGE - 1), signed(first, NOW + kt.SKEW + 1),
                        signed(signed(first, NOW), NOW)):
            self.assertRaises(ValueError, w.check_published, root, invalid, NOW)
        original = signed(first, NOW)
        self.assertEqual(w.check_published(root, original, NOW), (1, NOW))
        second = self.add(2, fresh())
        leaves = self.inspect_root(second)
        fork = output(list(reversed(leaves)), self.log.private)
        for invalid, clock in ((signed(fork, NOW + 1), NOW + 1), (signed(second, NOW - 1), NOW + 1),
                               (original, NOW - 1), (second, NOW + 1)):
            self.assertRaises(ValueError, w.check_published, root, invalid, clock)
        later = NOW + kt.MAX_AGE + 1
        self.assertRaises(ValueError, w.check_published, root, original, later)
        self.assertEqual(w.check_published(root, signed(second, later), later), (2, later))
        self.assertRaises(ValueError, w.check_published, root, signed(first, later), later)

    def test_public_watch_cli_checks_real_attachment_without_saving_leaves_or_other_signatures(self):
        self.configure()
        root = self.folder / "reader"
        root.mkdir(mode=0o700)
        now = int(time.time())
        data = self.add(1, fresh())
        receipt = w.observe(self.independent, data, now)
        w.attach(self.log, receipt, now)
        published = self.log.snapshot()
        extra = kt.sign_witness("unrelated.test", kt.Ed25519PrivateKey.generate(),
                                kt.body(NAME, self.inspect_root(data)), now)
        command = [sys.executable, "-B", w.__file__]
        subprocess.run(command + ["init-watch", str(root), "--operator", self.op,
                                  "--witness-key", self.witness], check=True, cwd=self.folder, timeout=10)

        def run(text):
            return subprocess.run(command + ["check-published", str(root)], input=text,
                                  cwd=self.folder, capture_output=True, text=True, timeout=10)

        wire = json.dumps(dict(published, checkpoint=published["checkpoint"] + extra))
        for text in (json.dumps(data), '{"leaves":"", ' + wire[1:], wire + " " * kt.MAX_RESPONSE):
            failed = run(text)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual(failed.stdout, "")
            self.assertNotIn(data["leaves"], failed.stderr)
        for _ in range(2):
            result = run(wire)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(json.loads(result.stdout), {"entries": 1, "receipt_unix_seconds": now})
        self.assertEqual([p.name for p in root.iterdir()], ["watch.db"])
        db_bytes = (root / "watch.db").read_bytes()
        self.assertIn(published["checkpoint"].encode(), db_bytes)
        for value in (data["leaves"].encode(), kt.decode(data["leaves"]), b"unrelated.test"):
            self.assertNotIn(value, db_bytes)

    def test_paired_monitor_requires_fresh_separate_receipt_on_a_nonempty_tree(self):
        root, second = self.paired()
        empty = self.log.snapshot()
        empty_sig = w.observe(self.independent, empty, NOW)
        self.assertRaises(ValueError, w.observe, root, empty, NOW, peer_receipt=empty_sig)
        data = self.add(1, fresh())
        sig = w.observe(self.independent, data, NOW)
        w.attach(self.log, sig, NOW)
        snapshot = self.log.snapshot()
        # A signature served inside the log is not the separate monitor's input.
        self.assertRaises(ValueError, w.observe, root, snapshot, NOW)
        self.assertRaises(ValueError, w.observe, self.independent, snapshot, NOW, peer_receipt=sig)
        for candidate, clock in ((empty_sig, NOW), (sig + sig, NOW), (sig, NOW - 301),
                                 (sig, NOW + 86401), ("", NOW)):
            self.assertRaises(ValueError, w.observe, root, snapshot, clock, peer_receipt=candidate)
        receipt = w.observe(root, snapshot, NOW + 1, peer_receipt=sig)
        kt.verify_note(data["checkpoint"] + receipt, self.op, self.inspect_root(data), second, NOW + 1)
        self.assertEqual(w.peer_note(data, self.op, second, receipt, NOW + 1)[1], NOW + 1)
        self.assertRaises(ValueError, w.observe, root, data, NOW + 2, peer_receipt=receipt)

    def test_paired_monitor_preserves_prefix_and_receipt_time_after_failure(self):
        root, _ = self.paired()
        data = self.add(1, fresh())
        old = w.observe(self.independent, data, NOW)
        recent = w.observe(self.independent, data, NOW + 10)
        w.observe(root, data, NOW + 10, peer_receipt=recent)
        self.assertRaises(ValueError, w.observe, root, data, NOW + 11, peer_receipt=old)
        # Even a valid external signature on another history cannot replace our previous prefix.
        alternate = [b"\x01" + kt.tag_for(user(2), SERVER) + fresh()]
        other = output(alternate, self.log.private)
        sig = kt.sign_witness("witness.test/key", self.key, kt.body(NAME, alternate), NOW + 12)
        self.assertRaises(ValueError, w.observe, root, data, NOW + 12, peer_receipt=sig)
        self.assertRaises(ValueError, w.observe, root, other, NOW + 12, peer_receipt=sig)
        grown = self.add(2, fresh())
        valid = w.observe(self.independent, grown, NOW + 13)
        w.observe(root, grown, NOW + 13, peer_receipt=valid)
        self.assertRaises(ValueError, w.observe, root, data, NOW + 14, peer_receipt=recent)

    def test_paired_monitor_rejects_reused_identities(self):
        for peer in (kt.vkey("peer.test", 4, kt.public(self.log.private)),
                     kt.vkey(NAME, 4, fresh()), kt.vkey("second.test", 4, fresh()), self.op):
            self.assertRaises(ValueError, w.init_monitor, self.independent, self.op, "second.test", peer=peer)
        self.assertFalse((self.independent / "monitor").exists())

    def test_verify_peer_cli_needs_no_private_material_and_prints_no_leaves(self):
        self.configure()
        data = self.add(1, fresh())
        now = int(time.time())
        path = self.folder / "receipt"
        path.write_text(w.observe(self.independent, data, now), encoding="utf-8")
        command = [sys.executable, "-B", w.__file__, "verify-peer", "--operator", self.op,
                   "--peer-key", self.witness, "--peer-receipt", str(path)]
        def verify(text):
            return subprocess.run(command, input=text, cwd=self.folder, capture_output=True, text=True,
                                  timeout=10)
        result = verify(json.dumps(data))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), {"entries": 1, "receipt_unix_seconds": now})
        self.assertNotEqual(verify('{"leaves":"", ' + json.dumps(data)[1:]).returncode, 0)
        path.write_bytes(b"X" * (kt.MAX_NOTE + 1))
        failed = verify(json.dumps(data))
        self.assertNotEqual(failed.returncode, 0)
        self.assertEqual(failed.stdout, "")
        self.assertNotIn(data["leaves"], failed.stderr)

    def test_multiple_signatures_and_corrupt_cosignature(self):
        self.configure()
        data = self.add(1, fresh())
        sig = w.observe(self.independent, data, NOW)
        unknown = kt.sign_witness("other.test", kt.Ed25519PrivateKey.generate(), "irrelevant\n", NOW)
        self.assertRaises(ValueError, w.attach, self.log, unknown, NOW)
        self.assertRaises(ValueError, w.attach, self.log, sig + sig, NOW)
        self.assertRaises(ValueError, w.attach, self.log, sig[:-4] + "XXXX\n", NOW)
        self.assertEqual(1, w.attach(self.log, unknown + sig, NOW))
        self.assertFalse(unknown in self.log.snapshot()["checkpoint"])

    def test_witness_submission_resync_and_privacy(self):
        self.configure()
        self.add(1, fresh())
        second = self.add(2, fresh())
        self.assertNotIn("witness.test", second["checkpoint"])
        requests = []
        def send(endpoint, data):
            self.assertEqual(URI, endpoint)
            requests.append(data)
            self.assertNotIn(user(1).encode(), data)
            self.assertNotIn(second["leaves"].encode(), data)
            if len(requests) == 1:
                self.assertTrue(data.startswith(b"old 0\n\n"))
                return 409, "text/x.tlog.size", b"1\n"
            self.assertTrue(data.startswith(b"old 1\n"))
            self.assertEqual(kt.b64(kt.tree(self.inspect_root(second)[1:])), data.splitlines()[1].decode())
            return 200, "text/plain", w.observe(self.independent, second, NOW).encode()
        self.assertEqual(2, w.submit(self.log, URI, post=send, now=NOW))
        self.assertRaises(ValueError, w.submit, self.log, URI, post=send, now=NOW + 3599)
        self.assertEqual(2, len(requests))
        def later(endpoint, data):
            self.assertTrue(data.startswith(b"old 2\n\n"))
            return 200, "text/plain", w.observe(self.independent, self.log.snapshot(), NOW + 3600).encode()
        self.assertEqual(2, w.submit(self.log, URI, post=later, now=NOW + 3600))

    def test_bad_witness_response_never_advances_accepted_state(self):
        self.configure()
        data = self.add(1, fresh())
        for i, result in enumerate([(404, "", b"absent"), (200, "", b"bad"), (409, "text/plain", b"1\n"),
                                    (409, "text/x.tlog.size", b"2\n"), (409, "text/x.tlog.size", b"01\n")]):
            self.assertRaises(ValueError, w.submit, self.log, URI, post=lambda *_: result, now=NOW + i * 3600)
            self.assertEqual(self.log.snapshot(), data)
        for invalid in [URI + "?secret", URI + "#fragment", URI.replace("https", "http"),
                        URI.replace("monitor.test", "user@monitor.test"), "https://monitor.test/not-the-route"]:
            self.assertRaises(ValueError, w.address, invalid)

    def test_exact_witness_enabled_only_for_separate_key(self):
        os.environ["VELLIVEX_KT_WITNESS"] = kt.vkey("witness.test/key", 4, kt.public(self.log.private))
        self.assertRaises(ValueError, kt.Directory, self.host, SERVER)
        self.assertRaises(ValueError, w.init_monitor, self.host, self.op, "witness.test/key")


@contextmanager
def running(service):
    with service:
        thread = threading.Thread(target=service.serve_forever, args=(0.02,))
        thread.start()
        try:
            yield service
        finally:
            service.shutdown()
            thread.join()


class SidecarTest(unittest.TestCase):
    def test_offline_matrix_owner_and_anonymous_fetch(self):
        import vellivex_sealed as sidecar
        token = secrets.token_urlsafe(32)
        key = fresh()
        calls = []

        class Matrix(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, body):
                if self.headers["Authorization"] != "Bearer " + token:
                    self.send_error(401)
                    return
                raw = json.dumps(body).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                calls.append(self.path)
                self.reply({"user_id": user(1), "device_id": "TEST", "is_guest": False})

            def do_POST(self):
                calls.append((self.path, json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                self.reply(master(user(1), key))

        with tempfile.TemporaryDirectory() as tmp, running(ThreadingHTTPServer(("127.0.0.1", 0), Matrix)) as peer:
            root = Path(tmp).resolve()
            pin = kt.Directory.init(root, SERVER)
            app = sidecar.Application(sidecar.Mailboxes.init(root), sidecar.Matrix(SERVER, peer.server_port),
                                      kt.Directory(root, SERVER))
            with running(sidecar.Server(app, 0)) as service:
                def call(path, code, auth=None, body=None):
                    headers = {"Content-Type": "application/json"}
                    if auth:
                        headers["Authorization"] = "Bearer " + auth
                    with closing(http.client.HTTPConnection("127.0.0.1", service.server_port, timeout=5)) as conn:
                        conn.request("POST", sidecar.TRANSPARENCY + path, json.dumps(body or {}), headers)
                        with conn.getresponse() as response:
                            self.assertEqual(code, response.status)
                            self.assertIn("no-store", response.headers["Cache-Control"])
                            return json.loads(response.read())

                self.assertEqual([], kt.unpack(call("log", 200), pin))
                call("log", 400, token)
                call("log", 400, body={"account": user(1)})
                call("publish", 401)
                self.assertEqual([], calls)
                published = call("publish", 200, token)
                self.assertEqual(calls, [sidecar.WHOAMI, (sidecar.KEYS, {"device_keys": {user(1): []}, "timeout": 5000})])
                self.assertEqual(published, call("log", 200))
                self.assertEqual(1, len(kt.unpack(published, pin)))
                self.assertEqual(2, len(kt.unpack(call("revoke", 200, token), pin)))
                self.assertEqual(3, len(calls))
                self.assertEqual(sidecar.WHOAMI, calls[-1])


if __name__ == "__main__":
    unittest.main()
