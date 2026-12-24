# SPDX-License-Identifier: GPL-3.0-or-later
"""Disposable accounts and offline payment transcripts only. No external transport."""
from contextlib import closing
from copy import copy, deepcopy
import json
from pathlib import Path
import secrets
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

from synapse.api.errors import SynapseError
from synapse.module_api.errors import ConfigError
from synapse.types import create_requester

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER))
sys.path.insert(0, str(SERVER / "deploy"))
import manage
import test_start_fresh
from test_hardened import FixtureProvider
from test_hardened_pilot import claims
from vellivex_contact_state import ContactClosed
from vellivex_email_auth import EmailCodeModule, VerifyCode
from vellivex_email_state import AccountClosed, EmailState
from vellivex_profile_state import ProfileLedger
from vellivex_profiles import CONSENT, ReplacementResource, ReplacementService


class ReplacementTests(unittest.IsolatedAsyncioTestCase):
    billing = test_start_fresh.StartFreshTests.billing

    def setUp(self):
        test_start_fresh.StartFreshTests.setUp(self)
        c = self.client
        self.ledger = c.state.profiles = ProfileLedger(c.state, [c.localpart], prepare=True)
        c.api.create_login_token = AsyncMock(return_value="new-login")
        c.api.check_user_exists = AsyncMock(side_effect=lambda user: user if user in c.accounts else None)
        c.api.register_user = AsyncMock(side_effect=self.register)
        c.lifecycle.deactivate_account = AsyncMock(side_effect=self.deactivate)
        c.module.erasure, c.module.invited_emails = c.flow, None
        self.service = c.module.replacements = ReplacementService(c.module)

    async def register(self, localpart):
        c = self.client
        user = c.mxid(localpart)
        self.assertNotIn(user, c.accounts)
        info = c.accounts[user] = copy(c.accounts[c.mxid(c.other)])
        info.creation_ts = c.now
        return user

    async def deactivate(self, user, erase, requester, *, by_admin):
        self.assertTrue(erase)
        self.assertFalse(by_admin)
        self.assertEqual(requester.user.to_string(), user)
        self.client.accounts[user].is_deactivated = True

    async def post(self, operation, body, **kwargs):
        req = self.client.req(body, **kwargs)
        return await ReplacementResource(self.service, operation)._async_render_POST(req)

    async def request(self, owner=None):
        c = self.client
        c.now += 65
        status, body = await self.post("request", {"email": c.email}, owner=owner)
        self.assertEqual(status, 200)
        email, challenge = c.mailer.send.call_args.args
        self.assertEqual((email, challenge.purpose), (c.email, "replace_v1"))
        self.assertEqual(body, {"challenge_id": challenge.id})
        return dict(body, code=challenge.code, credential=secrets.token_urlsafe(32), consent=CONSENT)

    async def replace(self, owner=None):
        c = self.client
        body = await self.request(owner)
        result = await self.post("confirm", body, owner=owner)
        self.assertEqual(result, (200, {"profile_replacement": 1, "state": "complete"}))
        self.assertEqual(await self.post("status", {"credential": body["credential"]}), result)
        with self.assertRaises(SynapseError):
            await self.post("confirm", body, owner=owner)
        with self.assertRaises(SynapseError):
            await c.post("execute", {"credential": body["credential"]})
        new = c.state.localpart_for(c.email)
        self.assertNotEqual(new, owner or c.localpart)
        self.assertTrue(c.accounts[c.mxid(owner or c.localpart)].is_deactivated)
        self.assertFalse(c.accounts[c.mxid(new)].is_deactivated)
        self.assertFalse(c.accounts[c.mxid(c.other)].is_deactivated)
        return new

    async def test_pilot_preserves_original_signed_membership_across_two_replacements(self):
        c = self.client
        billing = self.billing(complimentary=True)
        original_proof = billing.cohort.db.read_bytes()
        self.assertTrue((await c.post("status", {}))[1]["replace_profile_v1"])
        self.assertNotIn("replace_profile_v1", (await c.post("status", {}, owner=c.other))[1])
        first = await self.replace()
        second = await self.replace(first)
        self.assertEqual(self.ledger.original(second), c.localpart)
        self.assertEqual([r[1] for r in self.ledger.checkpoint()["entries"]], [1, 2])
        self.assertEqual(billing.cohort.db.read_bytes(), original_proof)
        for user in (self.owner, c.mxid(first)):
            with self.assertRaises(ValueError):
                billing.act(user, "status", c.accounts[user].creation_ts)
            with self.assertRaises(ValueError):
                billing.close_account(user)
        current = billing.act(c.mxid(second), "status", c.now)
        self.assertTrue(current["complimentary"])
        self.assertEqual(claims(current["entitlement"], billing.key)[1], c.mxid(second))
        with self.assertRaises(ValueError):
            billing.act(c.mxid(second), "status", c.now+1)
        self.assertEqual(c.api.register_user.await_count, 2)
        c.api.create_login_token.assert_not_called()

    async def test_only_a_fresh_email_login_can_access_the_verified_new_registration(self):
        c = self.client
        self.billing(complimentary=True)
        c.module.invited_emails = {c.email}
        c.module.invited_localparts = {c.localpart}
        login = VerifyCode(c.module)
        def request_login():
            otp = c.state.issue(c.email, "192.0.2.18")
            c.state.set_delivery(otp.id, True)
            return c.req({"challenge_id": otp.id, "code": otp.code})
        stale = request_login()
        private = c.state.contacts.change(c.localpart, 0, "link", "reset")
        self.assertEqual(c.state.contacts.resolve(c.other, "token", private["token"]), c.localpart)
        new = await self.replace()
        self.assertIsNone(c.state.contacts.resolve(c.other, "token", private["token"]))
        with self.assertRaises(ContactClosed):
            c.state.contacts.read(c.localpart)
        with self.assertRaises(SynapseError):
            await login._async_render_POST(stale)
        c.now += 65
        self.assertEqual((await login._async_render_POST(request_login()))[0], 200)
        c.api.create_login_token.assert_awaited_once_with(c.mxid(new), duration_in_ms=60_000)
        c.now += 65
        del c.accounts[c.mxid(new)]
        with self.assertRaises(SynapseError):
            await login._async_render_POST(request_login())
        c.api.register_user.assert_awaited_once_with(new)

    async def test_paid_access_follows_the_payer_through_expiry_renewal_cancel_and_portal(self):
        c = self.client
        billing = self.billing(complimentary=False)
        payer = billing.subject(self.owner)
        original = billing.record(payer)
        new = c.mxid(await self.replace())
        registered = c.now
        self.assertEqual(billing.record(payer), original)
        self.assertIsNone(billing.record(billing.subject(new)))
        self.assertEqual(billing.provider.closed, [])
        self.assertEqual(billing.provider.nonces, {})
        sub = billing.provider.sessions["cs_fixture_old"]["subscription"]
        ticket = billing.act(new, "status", registered)["entitlement"]
        self.assertEqual(claims(ticket, billing.key)[1:], [new, str(c.now), str(100900)])
        c.now = 100900
        self.assertNotIn("entitlement", billing.act(new, "status", registered))
        sub["items"]["data"][0]["current_period_end"] += 3600
        self.assertEqual(billing.act(new, "status", registered)["state"], "active")
        # Only a synthetic writable transcript is allowed after migration.
        old = billing.provider
        billing.provider = FixtureProvider()
        billing.provider.sessions = old.sessions
        self.assertTrue(billing.act(new, "portal", registered)["url"].startswith("https://billing.stripe.com/"))
        sub["status"] = "canceled"
        self.assertNotIn("entitlement", billing.act(new, "status", registered))

    async def test_expired_canceled_or_swapped_provider_binding_does_not_retire_account(self):
        c = self.client
        billing = self.billing(complimentary=False)
        body = await self.request()
        sub = billing.provider.sessions["cs_fixture_old"]["subscription"]
        original = deepcopy(sub)
        for change in ({"status": "canceled"}, {"metadata": {"vellivex_binding": billing.subject(c.mxid(c.other))}},
                       {"latest_invoice": {"status": "open"}}):
            sub.update(change)
            with self.assertRaises(SynapseError):
                await self.post("confirm", body)
            sub.update(original)
        sub["items"]["data"][0]["current_period_end"] = c.now
        with self.assertRaises(SynapseError):
            await self.post("confirm", body)
        c.lifecycle.deactivate_account.assert_not_awaited()
        c.api.register_user.assert_not_awaited()
        self.assertEqual(self.ledger.pending(), [])
        self.assertEqual(c.state.localpart_for(c.email), c.localpart)

    async def test_armed_grant_blocks_migration_and_committed_erasure_outlives_access(self):
        c = self.client
        billing = self.billing(complimentary=False)
        await c.arm()
        self.assertEqual(await c.post("status", {}), (200, {"state": "armed"}))
        with self.assertRaises(SynapseError):
            await self.request()
        c.now += 1000
        with self.assertRaises(SynapseError):
            await c.challenge("enroll")
        # The phone has already authorized this handoff offline. Retrying must
        # still work after its paid receipt expires and cannot grant a new PIN.
        old = billing.provider
        billing.provider = FixtureProvider()
        billing.provider.sessions = old.sessions
        self.assertEqual(await c.post("execute", {"credential": c.credential}), (200, {"state": "complete"}))
        self.assertEqual(billing.provider.closed, ["/v1/subscriptions/sub_fixture"])
        self.assertEqual(self.ledger.checkpoint()["entries"], [])

    async def test_account_closure_after_replacement_cancels_only_the_original_purchase(self):
        c = self.client
        billing = self.billing(complimentary=False)
        new = await self.replace()
        old = billing.provider
        billing.provider = FixtureProvider()
        billing.provider.sessions = old.sessions
        c.now += 65
        action = {"email": c.email, "action": "close"}
        await c.post("request", action, owner=new)
        challenge = c.mailer.send.call_args.args[1]
        receipt = {"credential": c.credential}
        await c.post("confirm", dict(receipt, action="close", challenge_id=challenge.id, code=challenge.code), owner=new)
        for _ in range(2):
            self.assertEqual(await c.post("execute", receipt), (200, {"state": "complete"}))
        self.assertEqual(billing.provider.closed, ["/v1/subscriptions/sub_fixture"])
        self.assertIsNone(billing.record(billing.subject(self.owner)))
        with self.assertRaises(AccountClosed):
            c.state.issue(c.email, "192.0.2.18")
        self.assertEqual(c.state.localpart_for(c.email), new)

    async def test_challenge_bound_to_account_device_session_purpose_and_explicit_consent(self):
        c = self.client
        self.billing(complimentary=True)
        with self.assertRaises(SynapseError):
            await self.post("request", {"email": "other@example.test"})
        c.mailer.send.assert_not_called()
        body = await self.request()
        for change in ({"owner": c.other}, {"device": "linked"}):
            with self.assertRaises(SynapseError):
                await self.post("confirm", body, **change)
        req = c.req(body)
        req.identity = create_requester(self.owner, device_id="phone", access_token_id=42)
        with self.assertRaises(SynapseError):
            await ReplacementResource(self.service, "confirm")._async_render_POST(req)
        for change in ({"consent": False}, {"target": c.other}, {"action": "close"}, {"credential": "short"}):
            with self.assertRaises(SynapseError):
                await self.post("confirm", dict(body, **change))
        self.assertIsNone(c.state.consume(body["challenge_id"], body["code"]))
        with self.assertRaises(SynapseError):
            await c.post("confirm", {k: v for k, v in dict(body, action="close").items() if k != "consent"})
        with self.assertRaises(SynapseError):
            await self.post("status", {"credential": body["credential"]})
        c.lifecycle.deactivate_account.assert_not_awaited()
        self.assertEqual(self.ledger.pending(), [])

    async def test_expired_exhausted_reissued_and_closure_codes_rejected(self):
        c = self.client
        self.billing(complimentary=True)
        stale, active = await self.request(), await self.request()
        bad = dict(active, code="00000000" if active["code"] != "00000000" else "11111111")
        for body in [stale] + [bad]*5 + [active]:
            with self.assertRaises(SynapseError):
                await self.post("confirm", body)
        expired = await self.request()
        c.now += 600
        with self.assertRaises(SynapseError):
            await self.post("confirm", expired)
        ordinary = await c.challenge("close")
        with self.assertRaises(SynapseError):
            await self.post("confirm", dict(active, code=ordinary["code"], challenge_id=ordinary["challenge_id"]))
        self.assertEqual(self.ledger.pending(), [])

    async def test_reserved_target_cannot_log_in_and_resume_survives_lost_deactivation_reply(self):
        c = self.client
        billing = self.billing(complimentary=True)
        body = await self.request()
        async def interrupted(*args, **kwargs):
            await self.deactivate(*args, **kwargs)
            raise TimeoutError()
        c.lifecycle.deactivate_account.side_effect = interrupted
        self.assertEqual(await self.post("confirm", body), (202, {"profile_replacement": 1, "state": "pending"}))
        row, = self.ledger.pending()
        self.assertEqual(row.stage, "reserved")
        self.assertFalse(self.ledger.valid_login(row.target, row.target_ts))
        with self.assertRaises(AccountClosed):
            c.state.issue(c.email, "192.0.2.18")
        with self.assertRaises(ValueError):
            billing.act(self.owner, "checkout", 123)
        with self.assertRaises(ValueError):
            billing.act(c.mxid(row.target), "status", row.target_ts)
        self.assertEqual((await self.post("status", {"credential": body["credential"]}))[0], 202)
        self.assertEqual(c.lifecycle.deactivate_account.await_count, 1)
        c.lifecycle.deactivate_account.side_effect = self.deactivate
        self.ledger = c.state.profiles = ProfileLedger(c.state, [])
        self.service = ReplacementService(c.module)
        await self.service.resume()
        await self.service.resume()
        self.assertEqual(self.ledger.status(body["credential"]), "complete")
        self.assertTrue(self.ledger.valid_login(row.target, row.target_ts))
        c.api.register_user.assert_awaited_once()
        self.assertEqual(c.lifecycle.deactivate_account.await_count, 2)

    async def test_existing_or_ambiguous_registration_cannot_be_adopted(self):
        c = self.client
        self.billing(complimentary=True)
        body = await self.request()
        with patch("vellivex_profiles.secrets.token_hex", return_value=c.other[3:]):
            with self.assertRaises(SynapseError):
                await self.post("confirm", body)
        async def lost_registration(localpart):
            await self.register(localpart)
            raise TimeoutError()
        c.api.register_user.side_effect = lost_registration
        self.assertEqual((await self.post("confirm", body))[0], 202)
        await self.service.resume()
        pending, = self.ledger.pending()
        self.assertEqual(pending.stage, "pending")
        self.assertFalse(self.ledger.valid_login(pending.target, c.now))
        c.lifecycle.deactivate_account.assert_not_awaited()
        self.assertEqual(self.ledger.status(body["credential"]), "pending")

    async def test_backup_roundtrip_requires_the_latest_chain_and_matrix_generation(self):
        c = self.client
        self.billing(complimentary=True)
        stale = self.ledger.checkpoint()
        new = await self.replace()
        snapshot = self.ledger.checkpoint()
        self.assertNotIn(c.email, json.dumps(snapshot))
        directory = self.root / "restore"
        restored = EmailState(directory / "email.sqlite", b"r"*32, c.state.identity_secret)
        ledger = restored.profiles = ProfileLedger(restored, [], prepare=True)
        with self.assertRaises(ValueError):
            ledger.restore(stale, snapshot["head"])
        altered = deepcopy(snapshot)
        altered["entries"][0][4] = c.other
        with self.assertRaises(ValueError):
            ledger.restore(altered, snapshot["head"])
        ledger.restore(snapshot, snapshot["head"])
        self.assertEqual(restored.localpart_for(c.email), new)
        self.assertFalse(ledger.valid_login(c.localpart, 123))
        with self.assertRaises(ValueError):
            ledger.restore(stale, stale["head"])
        with self.assertRaises(ConfigError):
            EmailCodeModule({"state": restored, "dev": True, "mailer": c.mailer}, c.api)
        stack = SimpleNamespace(meta={"domain": "example.test"}, compose=Mock())
        rows = self.owner + "|123|1\n" + c.mxid(new) + "|" + str(c.now) + "|0\n"
        stack.compose.return_value.stdout = rows.encode()
        manage.verify_profile_accounts(stack, snapshot, [])
        for wrong in (rows.splitlines()[0], rows.replace("|123|1", "|123|0"), rows.replace("|123|1", "|125|1")):
            stack.compose.return_value.stdout = wrong.encode()
            with self.assertRaises(ValueError):
                manage.verify_profile_accounts(stack, snapshot, [])

    async def test_restore_rejects_mixed_older_or_unverified_archives(self):
        snapshot = self.ledger.checkpoint()
        payload = self.root / "archive"
        payload.mkdir()
        later = self.root / "later"
        later.mkdir()
        for target in (payload, later):
            (target / "metadata.json").write_text(json.dumps({"profile_history": 1}))
            (target / "profile-history.json").write_text(json.dumps(snapshot))
        digest = "1"*64
        trusted = digest + ":" + snapshot["head"]
        self.assertEqual(manage.checked_profile_archive(payload, payload, digest, trusted), snapshot)
        for expected in (None, "", "0"*64 + ":" + snapshot["head"], digest + ":" + "0"*64):
            with self.assertRaises(ValueError):
                manage.checked_profile_archive(payload, payload, digest, expected)
        with self.assertRaises(ValueError):
            manage.checked_profile_archive(payload, later, digest, trusted)
        (payload / "profile-history.json").unlink()
        with self.assertRaises(ValueError):
            manage.checked_profile_archive(payload, payload, digest, trusted)

    async def test_ledger_corruption_or_an_unprovisioned_server_cannot_rebind_access(self):
        c = self.client
        self.billing(complimentary=True)
        new = await self.replace()
        with closing(c.state._connect()) as db, db:
            db.execute("UPDATE profile_replacements SET target_ts=target_ts+1")
        with self.assertRaises(ValueError):
            ProfileLedger(c.state, [c.localpart])
        self.assertFalse(self.ledger.valid_login(new, c.now+1))
        with self.assertRaises(ValueError):
            c.state.localpart_for(c.email)
        with self.assertRaises(ValueError):
            c.module.billing.act(c.mxid(new), "status", c.now+1)

    async def test_quota_and_restore_hold_fail_before_email_or_native_change(self):
        c = self.client
        billing = self.billing(complimentary=True)
        with patch("vellivex_profile_state.MAX_RECORDS", 0):
            with self.assertRaises(SynapseError):
                await self.request()
        billing.db.with_name("hardened-restore-review").touch()
        with self.assertRaises(SynapseError):
            await self.request()
        c.mailer.send.assert_not_called()
        c.api.register_user.assert_not_awaited()

    async def test_encrypted_profile_archive_restores_only_with_independent_latest_receipt(self):
        import shutil
        import sqlite3
        import subprocess
        import test_deploy
        if not (shutil.which("age") and shutil.which("age-keygen")):
            self.skipTest("Requires the age operator tools")
        c = self.client
        self.billing(complimentary=True)
        new = await self.replace()
        state, options = test_deploy.DeploymentTests.initialize_state(self)
        data = state / "synapse"
        manage.atomic_write(data / "identity-secret", c.state.identity_secret.hex())
        manage.atomic_write(data / "synapse-signing.key", "synthetic signing identity")
        manage.email_state(data)
        with closing(c.state._connect()) as src, closing(sqlite3.connect(data / "email.sqlite")) as dst:
            src.backup(dst)
        shutil.copy(self.ledger.marker, data / self.ledger.marker.name)
        identity = self.root / "age-key"
        usage = subprocess.run(["age-keygen", "-h"], capture_output=True, text=True, timeout=10)
        classic = ["-pq=false"] if "-pq" in usage.stdout + usage.stderr else []
        subprocess.run(["age-keygen", *classic, "-o", str(identity)], capture_output=True, check=True)
        recipient = subprocess.check_output(["age-keygen", "-y", str(identity)], text=True).strip()
        archive = self.root / "snapshot.age"
        rows = f"@{c.localpart}:{options.domain}|123|1\n@{new}:{options.domain}|{c.now}|0\n"

        def compose(*args, **kwargs):
            if "pg_dump" in args:
                kwargs["stdout"].write(b"synthetic-pg")
            if "pg_restore" in args:
                self.assertEqual(kwargs["stdin"].read(), b"synthetic-pg")
            return SimpleNamespace(stdout=rows.encode() if "-XAtq" in args else b"0")

        source = manage.Stack(state)
        with patch.object(source, "running", return_value=True), patch.object(source, "service_states", return_value=set()), \
                patch.object(source, "compose", side_effect=compose), patch("builtins.print"):
            manage.backup(source, archive, recipient)
        destination = self.root / "destination"
        manage.initialize(destination, options)
        target = manage.Stack(destination)
        trusted = manage.encrypted_digest(archive) + ":" + self.ledger.checkpoint()["head"]
        with patch.object(target, "database"), patch.object(target, "service_states", return_value=set()), \
                patch.object(target, "compose", side_effect=compose):
            with self.assertRaises(ValueError):
                manage.restore(target, archive, identity, archive, "0"*64 + trusted[64:])
            manage.restore(target, archive, identity, archive, trusted)
        recovered = manage.email_state(destination / "synapse")
        recovered.profiles = ProfileLedger(recovered, [])
        self.assertEqual(recovered.profiles.checkpoint(), self.ledger.checkpoint())
        self.assertEqual(recovered.localpart_for(c.email), new)
        self.assertFalse(recovered.profiles.eligible(new))

    async def test_preflight_proposes_only_the_three_exact_routes_and_rejects_drift(self):
        import check_profile_stage as preview
        import test_contact_deploy
        original = test_contact_deploy.original_proxy()
        _, enabled = preview.contacts.ingress(original)
        proposed = preview.candidate(enabled)
        self.assertEqual(proposed.replace(preview.ROUTES, b""), enabled)
        self.assertEqual(proposed.count(b"/erasure/replace-v1/"), 3)
        for unsafe in (original, proposed, enabled + b"# unknown\n"):
            with self.assertRaises(preview.contacts.Refused):
                preview.candidate(unsafe)
