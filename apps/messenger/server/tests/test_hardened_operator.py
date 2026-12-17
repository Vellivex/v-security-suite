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
ACCOUNT = "acct_fixture"
PRODUCT = "prod_fixture"
PORTAL = "bpc_fixture"
ENDPOINT = "we_fixture"
PRICE_DATA = {"id": PRICE, "currency": "gbp", "unit_amount": 499, "recurring": {"interval_count": 1, "interval": "month"},
              "active": True, "livemode": False, "billing_scheme": "per_unit", "type": "recurring", "product": PRODUCT}
PRICE_DATA["recurring"]["usage_type"] = "licensed"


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
        self.price = copy.deepcopy(PRICE_DATA)
        self.account = {"id": ACCOUNT}
        self.product = {"id": PRODUCT, "active": True, "livemode": False}
        self.portal = {"id": PORTAL, "active": True, "is_default": False, "livemode": False, "features": {
            "invoice_history": {"enabled": True}, "payment_method_update": {"enabled": True},
            "subscription_cancel": {"enabled": True, "mode": "at_period_end"}, "subscription_update": {"enabled": False}}}
        self.endpoint = {"id": ENDPOINT, "livemode": False, "status": "enabled", "enabled_events": sorted(op.BILLING_EVENTS),
                         "url": "https://test.invalid" + op.WEBHOOK_PATH}

    def api(self, method, path, fields=None):
        assert method == "GET"
        if path == "/v1/account":
            return self.account
        if path == "/v1/products/" + PRODUCT:
            return self.product
        if path == "/v1/billing_portal/configurations/" + PORTAL:
            return self.portal
        if path == "/v1/webhook_endpoints/" + ENDPOINT:
            return self.endpoint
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

        self.webhook = self.dir / "supplied-signature"
        op.atomic_write(self.webhook, "whsec_" + "fixture" * 4)
        op.atomic_write(self.args.restricted_key_file, self.fake.key)

    def configure(self, mode="test", review_key=None, **overrides):
        fields = {"account": ACCOUNT, "product": PRODUCT, "portal": PORTAL, "endpoint": ENDPOINT,
                  "webhook": self.webhook, "review_key": review_key, **overrides}
        op.configure(self.dir, PRICE, self.args.restricted_key_file, mode, self.pin, **fields)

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
        # The operator accepts classic age recipients. Newer age-keygen releases
        # default to hybrid keys, while older builds predate the -pq switch.
        usage = subprocess.run(["age-keygen", "-h"], capture_output=True, text=True, timeout=10)
        classic = ["-pq=false"] if "-pq" in usage.stdout + usage.stderr else []
        subprocess.run(["age-keygen", *classic, "-o", str(identity)], capture_output=True, check=True)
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
            self.configure()
            self.configure()
            config, block = op.options(self.dir)
            self.assertEqual(config["server_name"], "test.invalid")
            self.assertEqual(block["unrelated"], 123)
            self.assertEqual(block["hardened_billing"]["price_id"], PRICE)
            self.assertNotIn(self.fake.key, self.config.read_text())
            self.fake.price["unit_amount"] = 599
            with self.assertRaises(ValueError):
                self.configure()

    def test_staged_secrets_migrate_legacy_without_changing_the_issuer_or_other_fields(self):
        op.issuer(self.dir, self.pin)
        issuer_before = (self.dir / op.ISSUER).read_bytes()
        config, block = op.options(self.dir)
        block["hardened_billing"] = {"price_id": PRICE, "issuer_key_file": "/data/" + op.ISSUER,
            "stripe_restricted_key_file": "/data/" + op.CREDENTIAL, "legacy_option": "keep"}
        op.write_config(self.config, config)
        with patch.object(op, "provider", return_value=self.fake):
            self.configure()
            config_bytes = self.config.read_bytes()
            self.configure()
        self.assertEqual(config_bytes, self.config.read_bytes())
        settings = op.options(self.dir)[1]["hardened_billing"]
        self.assertEqual("keep", settings["legacy_option"])
        self.assertEqual(PORTAL, settings["portal_configuration_id"])
        self.assertEqual("/data/" + op.WEBHOOK_SECRET, settings["stripe_webhook_secret_file"])
        self.assertEqual(issuer_before, (self.dir / op.ISSUER).read_bytes())
        self.assertNotIn(self.webhook.read_bytes(), config_bytes)
        self.assertEqual(self.webhook.read_bytes(), (self.dir / op.WEBHOOK_SECRET).read_bytes())
        for name in (op.CREDENTIAL, op.WEBHOOK_SECRET):
            self.assertEqual(0o600, (self.dir / name).stat().st_mode & 0o777)

    def test_wrong_merchant_product_price_portal_or_hook_cannot_partly_enable_checkout(self):
        op.issuer(self.dir, self.pin)
        original = self.config.read_bytes()
        for resource_name, field, bad in (
            ("account", "id", "acct_different"), ("price", "product", "prod_elsewhere"),
            ("price", "billing_scheme", "tiered"), ("price", "transform_quantity", {"divide_by": 10}),
            ("product", "active", False), ("product", "livemode", True),
            ("portal", "id", "bpc_other"), ("portal", "is_default", True), ("portal", "active", False),
            ("portal", "livemode", True), ("endpoint", "url", "https://elsewhere.test" + op.WEBHOOK_PATH),
            ("endpoint", "status", "disabled"), ("endpoint", "livemode", True), ("endpoint", "enabled_events", ["*"]),
        ):
            with self.subTest(resource=resource_name, field=field):
                fake = FauxProvider()
                getattr(fake, resource_name)[field] = bad
                with patch.object(op, "provider", return_value=fake), self.assertRaises(ValueError):
                    self.configure()
                self.assertEqual(original, self.config.read_bytes())
                self.assertFalse((self.dir / op.CREDENTIAL).exists())
                self.assertFalse((self.dir / op.WEBHOOK_SECRET).exists())
        for feature, field, bad in (("subscription_cancel", "mode", "immediately"),
                ("subscription_cancel", "enabled", False), ("invoice_history", "enabled", False),
                ("payment_method_update", "enabled", False), ("subscription_update", "enabled", True)):
            fake = FauxProvider()
            fake.portal["features"][feature][field] = bad
            with self.subTest(feature=feature), patch.object(op, "provider", return_value=fake), self.assertRaises(ValueError):
                self.configure()
        with self.assertRaisesRegex(ValueError, "dedicated live"):
            self.configure(mode="live")
        self.assertEqual(original, self.config.read_bytes())

    def test_separate_review_credential_cannot_mask_wrong_runtime_key(self):
        op.issuer(self.dir, self.pin)
        review = self.dir / "review-only"
        wrong = FauxProvider()
        wrong.account["id"] = "acct_different"
        def pick(path, mode):
            return self.fake if path == review else wrong
        with patch.object(op, "provider", side_effect=pick), self.assertRaisesRegex(ValueError, "service key"):
            self.configure(review_key=review)
        self.assertFalse((self.dir / op.CREDENTIAL).exists())
        with patch.object(op, "provider", return_value=self.fake):
            self.configure(review_key=review)
        self.assertNotIn("review-only", self.config.read_text())

    def test_private_signature_and_matching_preexisting_pin_and_price_required(self):
        op.issuer(self.dir, self.pin)
        original = self.config.read_bytes()
        self.webhook.chmod(0o644)
        with self.assertRaises(ValueError):
            self.configure()
        self.webhook.chmod(0o600)
        op.atomic_write(self.webhook, "rk_test_accidental")
        with self.assertRaisesRegex(ValueError, "signing secret"):
            self.configure()
        self.assertEqual(original, self.config.read_bytes())
        op.atomic_write(self.webhook, "whsec_" + "fixture" * 4)
        config, block = op.options(self.dir)
        block["hardened_billing"] = {"price_id": "price_elsewhere"}
        op.write_config(self.config, config)
        with self.assertRaisesRegex(ValueError, "different billing"):
            self.configure()
        self.assertFalse((self.dir / op.CREDENTIAL).exists())

    def test_sandbox_rejects_the_live_server_before_loading_any_credential(self):
        config, _ = op.options(self.dir)
        config["server_name"] = "messenger.vellivex.com"
        op.write_config(self.config, config)
        with patch.object(op, "provider") as provider, self.assertRaisesRegex(ValueError, "separate hostnames"):
            self.configure()
        provider.assert_not_called()
        self.assertFalse((self.dir / op.CREDENTIAL).exists())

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
