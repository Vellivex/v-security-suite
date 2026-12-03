# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the follow-up against isolated synthetic Alpha21 deployment state."""
import json
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch
import test_alpha21_operator as baseline
from release_stripe_followup import BillingProfile, EVENT_PATH

op = baseline.operator
broker = baseline.broker


class StripeRolloutTests(TestCase):
    def setUp(self):
        f = self.fixture = baseline.Alpha21ReleaseTests()
        self.addCleanup(f.doCleanups)
        f.setUp()
        self.profile = BillingProfile()
        self.enterContext(patch.object(self.profile, "health"))
        original = json.loads(f.home.read_bytes())
        original["modules"][0]["config"].pop("hardened_billing")
        f.home.write_bytes(op.settings(json.dumps(original).encode(), True))
        f.proxy.write_bytes(op.ingress(f.proxy.read_bytes(), True))
        files = {}
        source = Path(__file__).resolve().parents[1]
        for name in self.profile.names:
            payload = f.bundle / "payload" / name
            payload.parent.mkdir(parents=True, exist_ok=True)
            payload.write_bytes((source / name).read_bytes())
            installed = f.src / name
            installed.parent.mkdir(parents=True, exist_ok=True)
            if name in ("vellivex_stripe_events.py", "vellivex_stripe_api.py"):
                self.assertFalse(installed.exists())
                before = None
            else:
                installed.write_bytes(("previous Alpha21 source at " + name).encode())
                before = broker.source_hash(installed)
            files[name] = {"before": [before], "after": broker.source_hash(payload)}
        self.manifest = {"profile": "billing", "files": files, "revision": "synthetic-stripe-followup"}
        self.saved = f.stack.state / self.profile.saved_name

    def install(self):
        f = self.fixture
        op.install(f.stack, f.bundle, self.manifest, True, f.archive, self.profile)

    def rollback(self):
        op.rollback(self.fixture.stack, self.saved, self.manifest, self.profile)

    def test_idempotent_install_adds_only_event_route_and_restores_original_state(self):
        f = self.fixture
        original = (f.home.read_bytes(), f.proxy.read_bytes(), f.ledger.read_bytes(), f.media.read_bytes())
        sources = {name: broker.source_hash(f.src / name) for name in self.profile.names}
        self.install()
        self.assertEqual(f.home.read_bytes(), original[0])
        self.assertEqual(f.proxy.read_bytes().replace((" " + EVENT_PATH).encode(), b""), original[1])
        self.assertEqual(f.proxy.read_text().count(EVENT_PATH), 1)
        self.assertEqual(f.ledger.read_bytes(), original[2])
        self.assertEqual(f.media.read_bytes(), original[3])
        self.assertTrue((f.src / "vellivex_stripe_events.py").is_file())
        self.install()
        self.assertEqual(f.stop.call_count, 1)
        self.rollback()
        self.assertEqual((f.home.read_bytes(), f.proxy.read_bytes(), f.ledger.read_bytes(), f.media.read_bytes()), original)
        self.assertEqual({name: broker.source_hash(f.src / name) for name in self.profile.names}, sources)
        self.assertEqual("rolled-back", (self.saved / "phase").read_text().strip())

    def test_backup_receipt_and_matching_group_option_are_required(self):
        f = self.fixture
        with self.assertRaisesRegex(ValueError, "group option"):
            op.install(f.stack, f.bundle, self.manifest, False, f.archive, self.profile)
        f.marker.write_bytes(b"wrong-backup-proof")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            self.install()
        f.stop.assert_not_called()
        self.assertFalse(self.saved.exists())

    def test_later_billing_activation_remains_healthy_and_blocks_old_rollback(self):
        f = self.fixture
        self.install()
        current = json.loads(f.home.read_bytes())
        current["modules"][0]["config"]["hardened_billing"] = {
            "price_id": "price_synthetic", "portal_configuration_id": "bpc_synthetic",
            "stripe_webhook_secret_file": "/data/hardened-stripe-webhook-secret"}
        f.home.write_text(json.dumps(current))
        rec = json.loads((self.saved / "manifest.json").read_text())
        op.verify_active(f.stack, self.saved, rec, self.profile)
        f.stop.reset_mock()
        with self.assertRaisesRegex(ValueError, "configuration drifted"):
            self.rollback()
        f.stop.assert_not_called()
        self.assertEqual(current, json.loads(f.home.read_bytes()))
        self.assertIn(EVENT_PATH, f.proxy.read_text())
        current["other"]["fixture"] = "independent change"
        f.home.write_text(json.dumps(current))
        with self.assertRaises(ValueError):
            op.verify_active(f.stack, self.saved, rec, self.profile)
