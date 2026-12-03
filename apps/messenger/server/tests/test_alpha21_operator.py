# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise guarded Stockholm installation and rollback on isolated synthetic state."""
import base64
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import release_alpha21 as operator

broker = operator.broker


class Alpha21ReleaseTests(TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.dir = Path(temporary.name)
        self.src = self.dir / "src"
        self.bundle = self.dir / "bundle"
        self.data = self.dir / "state/synapse"
        self.data.mkdir(parents=True)
        self.stack = SimpleNamespace(state=self.data.parent, compose=Mock())
        self.files = {}
        actual = Path(__file__).resolve().parents[1]
        for name in operator.FILES:
            installed, staged = self.src / name, self.bundle / "payload" / name
            installed.parent.mkdir(parents=True, exist_ok=True)
            staged.parent.mkdir(parents=True, exist_ok=True)
            staged.write_bytes((actual/name).read_bytes())
            if name in ("vellivex_group_calls.py", "vellivex_tools_sso.py"):
                previous = None
            else:
                installed.write_bytes(b"synthetic previous source\n")
                previous = broker.digest(installed.read_bytes())
            self.files[name] = {"before": [previous], "after": broker.digest(staged.read_bytes())}
        self.manifest = {"revision": "fixture", "files": self.files}
        self.pin = "synthetic-public-key"
        (self.bundle / "issuer.spki.b64").write_text(self.pin)
        self.home = self.data / "homeserver.yaml"
        self.home.write_text(json.dumps({"server_name": broker.DOMAIN,"max_upload_size": "5M",
            "modules": [{"module": "vellivex_email_auth.EmailCodeModule",
                         "config": {"hardened_billing": {"price_id": "price_fixture"}}}],
            "other": {"fixture": "unchanged"}}))
        self.proxy = self.stack.state / "Caddyfile"
        self.proxy.write_text("server {\n  @matrix path " + " ".join(broker.OLD_ROUTES + broker.NEW_ROUTES) + "\n}\n")
        self.ledger = self.data / "hardened-grandfather.sqlite"
        with sqlite3.connect(self.ledger) as db:
            db.execute("CREATE TABLE cohort (id, original_count, issuer)")
            db.execute("INSERT INTO cohort VALUES (1,3,?)", (self.pin,))
            db.execute("CREATE TABLE members (owner)")
            db.execute("INSERT INTO members VALUES ('synthetic-member')")
        self.media = self.data / "media-budget.sqlite"
        self.media.write_bytes(b"usage-counter")
        self.archive = self.dir / "fixture.age"
        self.archive.write_bytes(b"age-encryption.org/v1\nfixture-body")
        self.marker = self.dir / "fixture.age.verified"
        self.marker.write_bytes(base64.b64encode(hashlib.sha256(self.archive.read_bytes()).digest()))
        mocks = ExitStack()
        self.addCleanup(mocks.close)
        for name, value in (("SOURCE",self.src),("PROXY",self.proxy),("BACKUPS",self.dir),("PREVIOUS",self.dir/"unused")):
            mocks.enter_context(patch.object(broker,name,value))
        self.stop = mocks.enter_context(patch.object(broker,"stop_broker"))
        self.start = mocks.enter_context(patch.object(broker,"start_broker"))
        mocks.enter_context(patch.object(broker,"proxy_replace",side_effect=lambda _, data: self.proxy.write_bytes(data)))
        mocks.enter_context(patch.object(operator,"probe"))
        self.wait = mocks.enter_context(patch.object(operator,"wait_probe"))

    def install(self, groups=True):
        operator.install(self.stack, self.bundle, self.manifest, groups, self.archive)

    def rollback(self):
        operator.rollback(self.stack, self.stack.state / operator.PREVIOUS_NAME, self.manifest)

    def test_install_retry_and_rollback_preserve_accounts_budget_billing_and_other_settings(self):
        home, proxy, ledger = self.home.read_bytes(), self.proxy.read_bytes(), self.ledger.read_bytes()
        self.install()
        changed = json.loads(self.home.read_bytes())
        self.assertEqual(changed["max_upload_size"], "12M")
        self.assertEqual(changed["modules"][:-1], json.loads(home)["modules"])
        self.assertEqual(changed["other"], json.loads(home)["other"])
        self.assertIn("group-call/v1/capabilities", self.proxy.read_text())
        self.assertEqual(self.proxy.read_text().count("group-call/v1/"), 7)
        self.assertIn("hardened/web-access", self.proxy.read_text())
        self.install()
        self.assertEqual(self.stop.call_count, 1)
        self.rollback()
        self.assertEqual((self.home.read_bytes(),self.proxy.read_bytes(),self.ledger.read_bytes()),(home,proxy,ledger))
        self.assertEqual(self.media.read_bytes(), b"usage-counter")
        self.assertFalse((self.src/"vellivex_group_calls.py").exists())
        self.install(False)
        self.assertNotIn("group-call/v1/", self.proxy.read_text())

    def test_failed_public_check_rolls_back_every_source_and_both_configs(self):
        old = self.home.read_bytes(), self.proxy.read_bytes()
        self.wait.side_effect = [RuntimeError("synthetic unavailable"), None]
        with self.assertRaisesRegex(RuntimeError,"synthetic unavailable"):
            self.install()
        self.assertEqual((self.home.read_bytes(), self.proxy.read_bytes()), old)
        self.assertTrue((self.stack.state/operator.PREVIOUS_NAME/"phase").read_text().startswith("rolled-back"))
        operator.inspect(self.bundle, self.manifest)

    def test_invalid_receipt_and_drift_never_interrupt_running_server(self):
        self.marker.write_bytes(b"invalid")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            self.install()
        self.stop.assert_not_called()
        (self.src/"vellivex_calls.py").write_bytes(b"independent change")
        with self.assertRaisesRegex(ValueError, "Installed pilot source differs"):
            self.install()
        self.stop.assert_not_called()

    def test_rollback_rejects_newer_configuration_before_restart(self):
        self.install()
        self.stop.reset_mock()
        self.home.write_text('{"different":"deployment"}')
        with self.assertRaisesRegex(ValueError, "configuration drifted"):
            self.rollback()
        self.stop.assert_not_called()
