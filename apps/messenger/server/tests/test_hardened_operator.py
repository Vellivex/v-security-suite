# SPDX-License-Identifier: GPL-3.0-or-later
import contextlib
import copy
import hmac
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
from types import SimpleNamespace
from unittest import TestCase, skipUnless
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import hardened_billing as op

USER = "@vx_fixture:test.invalid"
SECRET = bytes(range(32))
OWNER = hmac.digest(SECRET, b"billing-v1\0" + USER.encode(), "sha256").hex()
SECOND = "1" * 64
PRICE = "price_fixture"
PRICE_DATA = {"id": PRICE, "currency": "gbp", "unit_amount": 499, "recurring": {"interval_count": 1, "interval": "month"},
              "active": True, "livemode": False}


def page(items, more=False):
    return {"data": copy.deepcopy(items), "has_more": more}


def session(sid, owner):
    return {"id": sid, "status": "open", "mode": "subscription", "created": 6000,
            "client_reference_id": owner, "livemode": False, "subscription": None}


class FauxProvider:
    live = False
    key = "rk_test_fixture"

    def __init__(self):
        self.open = [session("cs_open", SECOND)]
        self.completed = dict(session("cs_previous", OWNER), status="complete", customer="cus_fixture", subscription="sub_old")
        self.items = [{"id": "li_item", "quantity": 1, "price": {"id": PRICE}}]
        self.sub = {"id": "sub_old", "metadata": {"vellivex_binding": OWNER}, "livemode": False, "status": "active",
                    "customer": "cus_fixture", "items": page(self.items)}
        self.price = PRICE_DATA.copy()

    def api(self, method, path, fields=None):
        assert method == "GET"
        if path == "/v1/prices/" + PRICE:
            return self.price
        if path == "/v1/subscriptions":
            return page([self.sub])
        if path.endswith("/line_items"):
            return page(self.items)
        if path == "/v1/checkout/sessions":
            return page([self.completed]) if "subscription" in fields else page(self.open)
        raise AssertionError(path)


class HardenedOperatorTests(TestCase):
    def setUp(self):
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.pin = self.dir / "release-key.b64"
        self.config = self.dir / "homeserver.yaml"
        self.module = {"module": "vellivex_email_auth.EmailCodeModule", "config": {"unrelated": 123}}
        op.write_config(self.config, {"modules": [self.module], "server_name": "test.invalid"})
        self.fake = FauxProvider()
        self.stack = Mock(meta={"domain": "test.invalid"})
        self.stack.service_states.return_value = {"exited"}
        self.stack.compose.return_value.stdout = (USER + "\n").encode()
        op.atomic_write(self.dir / "identity-secret", SECRET.hex())
        with contextlib.closing(sqlite3.connect(self.dir / "email.sqlite")) as db, db:
            db.execute("CREATE TABLE erasure_authorizations(localpart TEXT,state TEXT)")
        self.args = SimpleNamespace(action="reconcile", apply=False, mode="test", price_id=PRICE,
                                    restricted_key_file=self.dir / "fixture-credential")

    def test_issuer_repeat_and_matching_pin(self):
        op.issuer(self.dir, self.pin)
        original = self.pin.read_bytes()
        private = self.dir / op.ISSUER
        self.assertEqual(private.stat().st_mode & 0o777, 0o600)
        self.assertNotIn(b"PRIVATE", original)
        op.issuer(self.dir, self.pin)
        self.assertEqual(original, self.pin.read_bytes())
        self.pin.write_text("another")
        with self.assertRaises(ValueError):
            op.issuer(self.dir, self.pin)
        private.unlink()
        with self.assertRaises(ValueError):
            op.issuer(self.dir, self.pin)
        self.assertFalse(private.exists())

    @skipUnless(shutil.which("age") and shutil.which("age-keygen"), "requires the age operator tools")
    def test_real_encrypted_backup_restore(self):
        identity = self.dir / "owner.agekey"
        subprocess.run(["age-keygen", "-o", str(identity)], capture_output=True, check=True)
        recipient = subprocess.check_output(["age-keygen", "-y", str(identity)], text=True).strip()
        op.issuer(self.dir, self.pin)
        output = self.dir / "issuer.age"
        op.backup(self.dir, recipient, output)
        with self.assertRaises(FileExistsError):
            op.backup(self.dir, recipient, output)
        (self.dir / op.ISSUER).unlink()
        op.restore_issuer(self.dir, output, identity, self.pin)
        op.issuer(self.dir, self.pin)
        self.pin.write_text("incorrect")
        with self.assertRaises(ValueError):
            op.verified_backup(output, identity, self.pin)

    def test_recovery_checks_pin_before_persisting_anything(self):
        op.issuer(self.dir, self.pin)
        path = self.dir / op.ISSUER
        original = path.read_bytes()
        path.unlink()
        mock_age = Mock(stdout=original)
        with patch.object(op.subprocess, "run", return_value=mock_age):
            public = self.pin.read_bytes()
            self.pin.write_text("wrong")
            with self.assertRaisesRegex(ValueError, "published issuer"):
                op.restore_issuer(self.dir, self.dir / "encrypted", self.dir / "identity", self.pin)
            self.assertFalse(path.exists())
            self.pin.write_bytes(public)
            op.restore_issuer(self.dir, self.dir / "encrypted", self.dir / "identity", self.pin)
            self.assertEqual(path.read_bytes(), original)
            op.restore_issuer(self.dir, self.dir / "encrypted", self.dir / "identity", self.pin)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)

    def test_config_reads_real_price_and_preserves_settings(self):
        op.issuer(self.dir, self.pin)
        with patch.object(op, "provider", return_value=self.fake):
            op.configure(self.dir, PRICE, self.args.restricted_key_file, "test", self.pin)
            op.configure(self.dir, PRICE, self.args.restricted_key_file, "test", self.pin)
            config, block = op.options(self.dir)
            self.assertEqual(config["server_name"], "test.invalid")
            self.assertEqual(block["unrelated"], 123)
            self.assertEqual(block["hardened_billing"]["price_id"], PRICE)
            self.assertNotIn(self.fake.key, self.config.read_text())
            self.fake.price["unit_amount"] = 599
            with self.assertRaises(ValueError):
                op.configure(self.dir, PRICE, self.args.restricted_key_file, "test", self.pin)

    def test_provider_mode_matches_restricted_key(self):
        op.atomic_write(self.args.restricted_key_file, self.fake.key)
        self.assertFalse(op.provider(self.args.restricted_key_file, "test").live)
        with self.assertRaises(ValueError):
            op.provider(self.args.restricted_key_file, "live")

    def test_inventory_rejects_duplicate_and_cross_customer(self):
        result = op.remote_records(self.fake, PRICE)
        self.assertEqual(result, {OWNER: ("cs_previous", 6000), SECOND: ("cs_open", 6000)})
        self.fake.open[0]["client_reference_id"] = OWNER
        with self.assertRaises(ValueError):
            op.remote_records(self.fake, PRICE)
        self.fake.open = []
        self.fake.completed["customer"] = "cus_different"
        with self.assertRaises(ValueError):
            op.remote_records(self.fake, PRICE)

    def test_refuses_stalled_provider_pagination(self):
        mock = Mock()
        mock.api.return_value = page([{"id": "cs_stuck"}], more=True)
        with self.assertRaises(ValueError):
            list(op.pages(mock, "/v1/checkout/sessions"))
        self.assertEqual(mock.api.call_count, 2)

    def test_reconcile_checks_ownership_and_preserves_flag_until_commit(self):
        flag = self.dir / op.FLAG
        flag.touch()
        with patch.object(op, "provider", return_value=self.fake):
            with self.assertRaisesRegex(ValueError, "missing or closed account"):
                op.review(self.stack, self.dir, self.args)
            self.assertTrue(flag.is_file())
            self.fake.open = []
            op.review(self.stack, self.dir, self.args)
            self.assertFalse((self.dir / "hardened.sqlite").exists())
            self.assertTrue(flag.is_file())
            self.args.apply = True
            self.stack.service_states.return_value = {"running"}
            with self.assertRaisesRegex(ValueError, "Stop Synapse"):
                op.review(self.stack, self.dir, self.args)
            self.stack.service_states.return_value = {"exited"}
            op.review(self.stack, self.dir, self.args)
            self.assertFalse(flag.exists())
        path = self.dir / "hardened.sqlite"
        with contextlib.closing(sqlite3.connect(path)) as db:
            row = db.execute("SELECT * FROM purchases").fetchall()
            self.assertEqual([(r[0], r[2], r[3]) for r in row], [(OWNER, 6000, "cs_previous")])
            flag.touch()
            op.apply_records(self.dir, {OWNER: ("cs_previous", 6000)})
            self.assertEqual(row, db.execute("SELECT * FROM purchases").fetchall())

    def test_completed_account_prevents_apply_but_pending_allows_billing_cleanup(self):
        with contextlib.closing(sqlite3.connect(self.dir / "email.sqlite")) as db, db:
            db.execute("INSERT INTO erasure_authorizations VALUES('vx_fixture','complete')")
        with self.assertRaises(ValueError):
            op.verify_accounts(self.stack, self.dir, {OWNER: ("cs_previous", 6000)})
        self.stack.compose.return_value.stdout = b""
        with contextlib.closing(sqlite3.connect(self.dir / "email.sqlite")) as db, db:
            db.execute("UPDATE erasure_authorizations SET state='pending'")
        op.verify_accounts(self.stack, self.dir, {OWNER: ("cs_previous", 6000)})

    def test_old_later_canceled_purchase_must_still_have_matching_price_and_owner(self):
        (self.dir / op.FLAG).touch()
        op.apply_records(self.dir, {OWNER: ("cs_old", 4000)})
        api = Mock(live=False)
        checkout = dict(session("cs_old", OWNER), status="complete", subscription={"status": "canceled"})
        def get(method, path, fields):
            self.assertEqual(method, "GET")
            return page(self.fake.items) if path.endswith("/line_items") else checkout
        api.api.side_effect = get
        op.verify_snapshot(self.dir, api, PRICE, {})
        checkout["client_reference_id"] = SECOND
        with self.assertRaises(ValueError):
            op.verify_snapshot(self.dir, api, PRICE, {})
        checkout["client_reference_id"] = OWNER
        with self.assertRaises(ValueError):
            op.verify_snapshot(self.dir, api, "price_other", {})
        checkout["subscription"]["status"] = "past_due"
        with self.assertRaises(ValueError):
            op.verify_snapshot(self.dir, api, PRICE, {})

    def test_empty_provider_review_refuses_past_billing(self):
        api = Mock(live=True)
        api.api.return_value = page([])
        op.verify_empty(self.dir, api)
        api.api.return_value = page([{"metadata": {"vellivex_binding": OWNER}}])
        with self.assertRaisesRegex(ValueError, "billing history"):
            op.verify_empty(self.dir, api)

    def test_prebilling_restore_uses_operator_attestation_and_no_commercial_credentials(self):
        flag = self.dir / op.FLAG
        flag.touch()
        source = self.dir / "history"
        source.write_text("Fixture Alpha11 deployment history.")
        args = SimpleNamespace(action="reconcile-never-enabled", apply=True, confirm_never_enabled=False,
                               deployment_evidence=source)
        with self.assertRaises(ValueError):
            op.review(self.stack, self.dir, args)
        args.confirm_never_enabled = True
        (self.dir / op.CREDENTIAL).touch()
        with self.assertRaises(ValueError):
            op.review(self.stack, self.dir, args)
        self.assertTrue(flag.is_file())
        (self.dir / op.CREDENTIAL).unlink()
        with patch.object(op, "provider", side_effect=AssertionError("no network")):
            op.review(self.stack, self.dir, args)
        self.assertFalse(flag.exists())
        self.assertTrue((self.dir / "hardened-never-enabled-review").is_file())
