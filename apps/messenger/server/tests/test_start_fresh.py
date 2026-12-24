# SPDX-License-Identifier: GPL-3.0-or-later
"""Only local resources, temporary databases, synthetic accounts and an in-process read-only provider."""

import base64
from pathlib import Path
import sys
import unittest
from unittest.mock import AsyncMock

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from synapse.api.errors import SynapseError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import test_erasure_endpoint
from test_hardened import FixtureProvider, dedicated_settings
from vellivex_email_auth import VerifyCode
from vellivex_email_state import AccountClosed, EmailState, normalize_email
from vellivex_hardened import HardenedBilling
from vellivex_hardened_pilot import ISSUER, SKU


class ReadOnlyProvider(FixtureProvider):
    def api(self, method, path, fields=None, nonce=None):
        if method != "GET" or path != "/v1/checkout/sessions/cs_fixture_old":
            raise AssertionError("No provider changes or checkout may occur during a replacement check")
        return super().api(method, path, fields, nonce)


class StartFreshTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        # Reuse the local Synapse request/response harness without inheriting its test cases.
        self.client = client = test_erasure_endpoint.ErasureTests()
        client.enterContext = self.enterContext
        client.setUp()
        self.owner = client.mxid(client.localpart)
        self.next_email = "fresh@example.test"
        self.next_id = client.mxid(client.state.localpart_for(self.next_email))
        self.root = Path(client.root)

    def billing(self, *, complimentary):
        client = self.client
        key = ec.generate_private_key(ec.SECP256R1())
        issuer = self.root / ISSUER
        issuer.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                             serialization.NoEncryption()))
        issuer.chmod(0o600)
        provider = ReadOnlyProvider()
        settings = {"issuer_key_file": str(issuer), "price_id": "price_fixture", **dedicated_settings(self.root)}
        client.module.billing = billing = HardenedBilling(client.module, settings, provider, lambda: client.now)
        if complimentary:
            with billing.cohort.locked():
                billing.cohort.initialize([(self.owner, 123)], "fixture", 1, key)
        else:
            subject = billing.subject(self.owner)
            billing.save(subject, "fixture", client.now, "cs_fixture_old")
            provider.sessions["cs_fixture_old"] = {
                "id": "cs_fixture_old", "livemode": False, "mode": "subscription", "status": "complete",
                "customer": "cus_fixture", "client_reference_id": subject,
                "subscription": {
                    "id": "sub_fixture", "customer": "cus_fixture", "status": "active",
                    "metadata": {"vellivex_binding": subject},
                    "items": {"data": [{"quantity": 1, "price": provider.price, "current_period_end": client.now + 900}]},
                    "latest_invoice": {"status": "paid", "currency": "gbp", "amount_paid": 499},
                },
            }
        return billing

    def check_receipt(self, billing, complimentary):
        result = billing.act(self.owner, "status", 123)
        self.assertEqual(result["state"], "active")
        self.assertIs(result.get("complimentary", False), complimentary)
        version, data, signature = result["entitlement"].split(".")
        self.assertEqual(version, "VXH1")
        def decode(s):
            return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))
        billing.key.public_key().verify(decode(signature), (version + "." + data).encode(), ec.ECDSA(hashes.SHA256()))
        self.assertEqual(decode(data).decode().splitlines()[:2], [SKU, self.owner])
        self.assertNotIn("entitlement", billing.act(self.next_id, "status", 123))
        self.assertIsNone(billing.record(billing.subject(self.next_id)))
        if complimentary:
            self.assertNotIn("entitlement", billing.act(self.owner, "status", 124))
        self.assertEqual(billing.provider.closed, [])
        self.assertEqual(billing.provider.nonces, {})

    async def check_unsupported_replacement(self, complimentary):
        client = self.client
        billing = self.billing(complimentary=complimentary)
        self.check_receipt(billing, complimentary)
        original = billing.record(billing.subject(self.owner))
        original_proof = billing.cohort.db.read_bytes() if complimentary else None
        self.assertEqual(await client.post("status", {}), (200, {"state": "unarmed"}))
        self.assertEqual(client.state.localpart_for(normalize_email("OWNER@EXAMPLE.TEST")), client.localpart)
        with self.assertRaises(SynapseError):
            await client.post("request", {"email": client.email, "action": "replace_profile"})
        with self.assertRaises(SynapseError):
            await client.post("request", {"email": self.next_email, "action": "close"})
        client.mailer.send.assert_not_called()
        # Even a valid closure code must not imply consent to rotate or keep an account.
        body = {**await client.challenge("close"), "credential": client.credential}
        for attempt in (dict(body, action="replace_profile"), dict(body, keep_email=True),
                        dict(body, destination=self.next_id), dict(body, keep_subscription=True)):
            with self.assertRaises(SynapseError):
                await client.post("confirm", attempt)
        with self.assertRaises(SynapseError):
            await client.post("execute", {"credential": client.credential})
        self.assertEqual(client.state.erasure_status(client.localpart), "unarmed")
        self.assertEqual(client.state.pending_erasures(), [])
        client.lifecycle.deactivate_account.assert_not_awaited()
        self.assertEqual(original, billing.record(billing.subject(self.owner)))
        if complimentary:
            self.assertEqual(original_proof, billing.cohort.db.read_bytes())
        self.check_receipt(billing, complimentary)

    async def test_unsupported_same_email_request_preserves_original_paid_subscription(self):
        await self.check_unsupported_replacement(False)

    async def test_unsupported_same_email_request_preserves_exact_signed_pilot_membership(self):
        await self.check_unsupported_replacement(True)

    async def test_closed_identity_cannot_be_reopened_or_recovered_with_the_new_login(self):
        client = self.client
        client.api.create_login_token = AsyncMock(return_value="synthetic-login")
        client.api.register_user = AsyncMock()
        client.api.check_user_exists = AsyncMock(return_value=False)
        login = VerifyCode(client.module)
        async def verify(challenge):
            return await login._async_render_POST(client.req({"challenge_id": challenge.id, "code": challenge.code}))

        stale = client.state.issue(client.email, "192.0.2.18")
        client.state.set_delivery(stale.id, True)
        request = {**await client.challenge("close"), "credential": client.credential}
        self.assertEqual(await client.post("confirm", request), (200, {"state": "pending"}))
        self.assertEqual(await client.post("execute", {"credential": client.credential}),
                         (200, {"state": "complete"}))
        client.module.billing.close_account.assert_called_once_with(self.owner)
        with self.assertRaises(AccountClosed):
            client.state.issue(client.email, "192.0.2.18")
        with self.assertRaises(SynapseError):
            await verify(stale)
        with self.assertRaises(SynapseError):
            await login._async_render_POST(client.req({"credential": client.credential}))
        client.api.create_login_token.assert_not_awaited()

        fresh = client.state.issue(self.next_email, "192.0.2.18")
        with self.assertRaises(SynapseError):
            await verify(fresh)
        client.api.register_user.assert_not_awaited()
        client.state.set_delivery(fresh.id, True)
        self.assertEqual((await verify(fresh))[0], 200)
        self.assertNotEqual(self.owner, self.next_id)
        client.api.register_user.assert_awaited_once_with(client.state.localpart_for(self.next_email))
        self.assertEqual(client.api.create_login_token.await_args.args, (self.next_id,))
        with self.assertRaises(SynapseError):
            await verify(fresh)
        # The closure receipt has no authority over the replacement, including after a restore.
        restored = EmailState(self.root / "restore", b"r"*32, client.state.identity_secret)
        restored.import_closures(client.state.export_closures())
        with self.assertRaises(AccountClosed):
            restored.issue(client.email, "192.0.2.18")
        self.assertEqual(restored.lookup_credential(client.credential), (client.localpart, "pending"))
        self.assertEqual(restored.erasure_status(client.state.localpart_for(self.next_email)), "unarmed")
        self.assertEqual(client.lifecycle.deactivate_account.await_count, 1)
