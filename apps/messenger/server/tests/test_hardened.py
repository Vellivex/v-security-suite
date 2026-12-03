# SPDX-License-Identifier: GPL-3.0-or-later
import base64
import copy
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from vellivex_hardened import HardenedBilling, SKU, checked_url


def dedicated_settings(directory):
    endpoint_secret = directory / "fixture-events"
    endpoint_secret.write_text("whsec_" + "fixture" * 6)
    endpoint_secret.chmod(0o600)
    return {"portal_configuration_id": "bpc_fixture", "stripe_webhook_secret_file": str(endpoint_secret)}


class FixtureProvider:
    live = False

    def __init__(self):
        self.price = {"id": "price_fixture", "unit_amount": 499, "currency": "gbp", "active": True,
                      "livemode": False, "recurring": {"interval": "month", "interval_count": 1}}
        self.sessions = {}
        self.nonces = {}
        self.fail_once = False
        self.closed = []

    def api(self, method, path, fields=None, nonce=None):
        if path == "/v1/prices/price_fixture":
            return self.price.copy()
        if path == "/v1/checkout/sessions":
            if method == "GET":
                return {"data": list(copy.deepcopy(self.sessions).values()), "has_more": False}
            if nonce not in self.nonces:
                identifier = "cs_fixture_" + str(len(self.sessions))
                self.nonces[nonce] = identifier
                self.sessions[identifier] = {"id": identifier, "client_reference_id": fields["client_reference_id"],
                                             "mode": "subscription", "livemode": False, "status": "open",
                                             "metadata": {"vellivex_attempt": fields.get("metadata[vellivex_attempt]")},
                                             "url": "https://checkout.stripe.com/c/pay/fixture", "subscription": None}
            if self.fail_once:
                self.fail_once = False
                raise TimeoutError()
            return copy.deepcopy(self.sessions[self.nonces[nonce]])
        if path.startswith("/v1/checkout/sessions/"):
            identifier = path.split("/")[4]
            if path.endswith("/line_items"):
                return {"data": [{"quantity": 1, "price": self.price}], "has_more": False}
            if path.endswith("/expire"):
                self.sessions[identifier]["status"] = "expired"
            return copy.deepcopy(self.sessions[identifier])
        if path == "/v1/billing_portal/sessions":
            assert fields["customer"] == "cus_fixture" and fields["configuration"] == "bpc_fixture"
            return {"url": "https://billing.stripe.com/p/session/fixture"}
        if method == "DELETE" and path.startswith("/v1/subscriptions/"):
            self.closed.append(path)
            return {"status": "canceled"}
        raise AssertionError((method, path))


class HardenedTests(unittest.TestCase):
    def setUp(self):
        folder = Path(self.enterContext(TemporaryDirectory()))
        self.now = 100_000
        self.issuer = ec.generate_private_key(ec.SECP256R1())
        keyfile = folder / "issuer"
        keyfile.write_bytes(self.issuer.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                      serialization.NoEncryption()))
        keyfile.chmod(0o600)
        self.provider = FixtureProvider()
        self.state = SimpleNamespace(database=folder / "email.sqlite", identity_secret=b"i" * 32,
                                     erasure_status=Mock(return_value="unarmed"))
        self.module = SimpleNamespace(state=self.state, api=SimpleNamespace(register_web_resource=Mock()))
        self.flow = HardenedBilling(self.module, {"issuer_key_file": str(keyfile), "price_id": "price_fixture", **dedicated_settings(folder)},
                                    self.provider, lambda: self.now)
        self.owner = "@fixture:example.test"
        self.other = "@another:example.test"

    def subscribe(self):
        self.flow.act(self.owner, "checkout")
        item = next(iter(self.provider.sessions.values()))
        sub = {"id": "sub_fixture", "customer": "cus_fixture", "status": "active",
               "metadata": {"vellivex_binding": self.flow.subject(self.owner)},
               "items": {"data": [{"quantity": 1, "price": self.provider.price, "current_period_end": self.now + 1800}]},
               "latest_invoice": {"status": "paid", "currency": "gbp", "amount_paid": 499}}
        item.update(status="complete", customer="cus_fixture", subscription=sub)
        return item, sub

    def test_checked_price_receipt_and_account_binding(self):
        self.subscribe()
        active = self.flow.act(self.owner, "status")
        self.assertEqual(active["state"], "active")
        prefix, payload, signature = active["entitlement"].split(".")
        decode = lambda value: base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
        self.issuer.public_key().verify(decode(signature), (prefix + "." + payload).encode(),
                                        ec.ECDSA(hashes.SHA256()))
        self.assertEqual(prefix, "VXH1")
        self.assertEqual(decode(payload).decode().splitlines(),
                         [SKU, self.owner, str(self.now), str(self.now + 1800)])
        self.assertEqual(self.flow.act(self.other, "status"), {"state": "available"})
        self.assertIn("billing.stripe.com/", self.flow.act(self.owner, "portal")["url"])

    def test_no_receipt_for_free_unpaid_inactive_or_expired_subscription(self):
        _, sub = self.subscribe()
        for invoice, status in ((None, "active"), ({"status":"open"}, "active"),
                                ({"status":"paid","currency":"gbp","amount_paid":0}, "active"),
                                (sub["latest_invoice"], "past_due")):
            with self.subTest(invoice=invoice, subscription=status):
                sub.update(latest_invoice=invoice, status=status)
                self.assertEqual(self.flow.act(self.owner, "status"), {"state": "pending", "can_manage": True})
        sub.update(latest_invoice={"status":"paid","currency":"gbp","amount_paid":499},status="active")
        sub["items"]["data"][0]["current_period_end"] = self.now
        self.assertEqual(self.flow.act(self.owner, "status"), {"state": "pending", "can_manage": True})

    def test_unconfigured_denied_and_price_changes_rejected(self):
        disabled = HardenedBilling(self.module)
        self.assertEqual(disabled.act(self.owner, "checkout"), {"state": "unavailable"})
        for field, value in (("unit_amount", 4990), ("currency","usd"), ("livemode",True), ("active",False)):
            original = self.provider.price[field]
            self.provider.price[field] = value
            with self.assertRaises(ValueError):
                self.flow.act(self.owner, "checkout")
            self.provider.price[field] = original
        self.assertEqual(len(self.provider.sessions), 0)

    def test_retry_and_parallel_checkout_return_one_session(self):
        self.provider.fail_once = True
        with self.assertRaises(TimeoutError):
            self.flow.act(self.owner, "checkout")
        with ThreadPoolExecutor(max_workers=5) as pool:
            results = list(pool.map(lambda _: self.flow.act(self.owner, "checkout"), range(5)))
        self.assertTrue(all(item == results[0] for item in results))
        self.assertEqual(len(self.provider.sessions), 1)
        self.assertEqual(self.flow.act(self.owner, "status"), {"state": "pending", "checkout_open": True})
        self.flow.close_account(self.owner)
        self.assertEqual(next(iter(self.provider.sessions.values()))["status"], "expired")

    def test_closure_bound_to_owner_and_retry(self):
        session, sub = self.subscribe()
        self.flow.close_account(self.other)
        self.assertEqual(self.provider.closed, [])
        sub["metadata"]["vellivex_binding"] = self.flow.subject(self.other)
        with self.assertRaises(ValueError):
            self.flow.close_account(self.owner)
        with self.assertRaises(ValueError):
            self.flow.act(self.owner, "portal")
        sub["metadata"]["vellivex_binding"] = self.flow.subject(self.owner)
        session["client_reference_id"] = self.flow.subject(self.other)
        with self.assertRaises(ValueError):
            self.flow.act(self.owner, "status")
        session["client_reference_id"] = self.flow.subject(self.owner)
        self.flow.close_account(self.owner)
        self.flow.close_account(self.owner)
        self.assertEqual(self.provider.closed, ["/v1/subscriptions/sub_fixture"])
        self.assertIsNone(self.flow.record(self.flow.subject(self.owner)))

    def test_restore_hold_and_pending_erasure(self):
        self.flow.act(self.owner, "checkout")
        self.flow.db.with_name("hardened-restore-review").touch()
        with self.assertRaises(RuntimeError):
            self.flow.act(self.owner, "portal")
        with self.assertRaises(RuntimeError):
            self.flow.close_account(self.owner)
        with self.assertRaises(RuntimeError):
            self.flow.act(self.owner, "checkout")
        self.flow.db.with_name("hardened-restore-review").unlink()
        self.state.erasure_status.return_value = "pending"
        with self.assertRaises(ValueError):
            self.flow.act(self.owner, "checkout")
        self.assertEqual(len(self.provider.sessions), 1)
        with self.assertRaises(ValueError):
            checked_url("https://billing.stripe.com.example.test/p/session/x", "billing.stripe.com")
