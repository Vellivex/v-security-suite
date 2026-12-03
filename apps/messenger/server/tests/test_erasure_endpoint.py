# SPDX-License-Identifier: GPL-3.0-or-later
from io import BytesIO
import json
from pathlib import Path
import secrets
import sqlite3
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from synapse.api.errors import SynapseError
from synapse.types import create_requester

from vellivex_email_auth import VerifyCode
from vellivex_email_state import AccountClosed, AddressBudget, EmailState
from vellivex_erasure import AccountErasure, ErasureResource


class ErasureTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.root = self.enterContext(TemporaryDirectory())
        self.now = 100000
        self.state = EmailState(Path(self.root) / "broker", b"a"*32, b"i"*32, now=lambda: self.now,
                                day_limit=50, email_hour_limit=30, ip_hour_limit=30)
        self.email = "owner@example.test"
        self.localpart = self.state.localpart_for(self.email)
        self.other = self.state.localpart_for("other@example.test")
        self.accounts = {}
        for name in (self.localpart, self.other):
            self.accounts[self.mxid(name)] = SimpleNamespace(is_guest=False, is_admin=False, appservice_id=None,
                                                              is_deactivated=False, user_type=None)
        self.lifecycle = SimpleNamespace(deactivate_account=AsyncMock(side_effect=self.deactivate))
        self.api = SimpleNamespace(
            _hs=SimpleNamespace(get_deactivate_account_handler=lambda: self.lifecycle),
            get_user_by_req=AsyncMock(side_effect=lambda req: req.identity),
            get_userinfo_by_id=AsyncMock(side_effect=lambda uid: self.accounts.get(uid)),
            is_mine=lambda user: user.domain == "example.test",
            get_qualified_user_id=self.mxid, defer_to_thread=self.run_sync,
            register_web_resource=Mock(), looping_background_call=Mock(),
        )
        self.mailer = Mock()
        self.module = SimpleNamespace(state=self.state, api=self.api, dev=True, mailer=self.mailer,
                                      requests=AddressBudget(), verifications=AddressBudget(), invited_localparts=None,
                                      mail_slots=SimpleNamespace(acquire=AsyncMock(), release=Mock()))
        self.flow = AccountErasure(self.module)
        self.credential = secrets.token_urlsafe(32)

    @staticmethod
    def mxid(localpart):
        return f"@{localpart}:example.test"

    @staticmethod
    async def run_sync(function, *args):
        return function(*args)

    async def deactivate(self, subject, erase, requester, *, by_admin):
        self.assertEqual(subject, self.mxid(self.localpart))
        self.assertEqual(subject, requester.user.to_string())
        self.assertTrue(erase)
        self.assertFalse(by_admin)
        self.accounts[subject].is_deactivated = True
        return False  # Identity-server unbinding support is independent of successful deactivation.

    def req(self, body, *, owner=None, device="phone", **attributes):
        identity = create_requester(self.mxid(owner or self.localpart), device_id=device, access_token_id=17, **attributes)
        return SimpleNamespace(identity=identity, args={}, content=BytesIO(json.dumps(body).encode()),
                               getHeader=lambda name: "application/json", setHeader=Mock(),
                               getClientAddress=lambda: SimpleNamespace(host="192.0.2.18"))

    async def post(self, op, body, **kwargs):
        return await ErasureResource(self.flow, op)._async_render_POST(self.req(body, **kwargs))

    async def challenge(self, action):
        self.now += 65
        self.assertEqual((await self.post("request", {"email":self.email, "action":action}))[0], 200)
        email, code = self.mailer.send.call_args.args
        self.assertEqual(email, self.email)
        self.assertEqual(code.purpose, action)
        return {"action":action, "challenge_id":code.id, "code":code.code}

    async def arm(self, credential=None):
        body = {**await self.challenge("enroll"), "credential":credential or self.credential}
        self.assertEqual(await self.post("confirm", body), (200, {"state":"armed"}))
        return body

    async def test_owner_device_purpose_and_ordinary_session_are_required(self):
        with self.assertRaises(SynapseError):
            await self.post("request", {"action":"enroll", "email":"other@example.test"})
        with self.assertRaises(SynapseError):
            await self.post("request", {"action":"enroll", "email":self.email, "user_id":self.mxid(self.other)})
        with self.assertRaises(SynapseError):
            await self.post("request", {"action":"enroll", "email":self.email}, authenticated_entity=self.mxid(self.other))
        self.mailer.send.assert_not_called()
        body = {**await self.challenge("enroll"), "credential":self.credential}
        for kwargs in ({"device":"unrelated"}, {"owner":self.other}):
            with self.assertRaises(SynapseError):
                await self.post("confirm", body, **kwargs)
        with self.assertRaises(SynapseError):
            await self.post("confirm", {"action":"revoke","challenge_id":body["challenge_id"],"code":body["code"]})
        self.assertIsNone(self.state.consume(body["challenge_id"], body["code"]))
        self.accounts[self.mxid(self.localpart)].is_admin=True
        with self.assertRaises(SynapseError):
            await self.post("confirm", body)
        self.lifecycle.deactivate_account.assert_not_awaited()

    async def test_replay_rotation_revocation_and_exact_device_status(self):
        first = await self.arm()
        self.assertEqual(await self.post("confirm", first), (200, {"state":"armed"}))
        wrong = secrets.token_urlsafe(32)
        self.assertEqual(await self.post("status", {"credential":wrong}), (200, {"state":"unarmed"}))
        self.assertEqual(await self.post("status", {"credential":self.credential}), (200, {"state":"armed"}))
        second = await self.arm(wrong)
        with self.assertRaises(SynapseError):
            await self.post("confirm", first)
        with self.assertRaises(SynapseError):
            await self.post("execute", {"credential":self.credential})
        revoke = await self.challenge("revoke")
        for _ in range(2):
            self.assertEqual(await self.post("confirm", revoke), (200, {"state":"unarmed"}))
        with self.assertRaises(SynapseError):
            await self.post("execute", {"credential":wrong})
        with self.assertRaises(SynapseError):
            await self.post("confirm", second)
        self.lifecycle.deactivate_account.assert_not_awaited()

    async def test_commit_retry_native_completion_and_backup_privacy(self):
        await self.arm()
        self.now += 65
        login = self.state.issue(self.email, "192.0.2.18")
        self.state.set_delivery(login.id, True)
        self.lifecycle.deactivate_account.side_effect = RuntimeError("synthetic connection loss")
        self.assertEqual(await self.post("execute", {"credential":self.credential}), (202, {"state":"pending"}))
        self.assertIsNone(self.state.consume(login.id, login.code))
        with self.assertRaises(AccountClosed):
            self.state.issue(self.email, "192.0.2.18")
        self.assertEqual(await self.post("execute", {"credential":self.credential}), (202, {"state":"pending"}))
        self.lifecycle.deactivate_account.assert_awaited_once()
        self.now += 61
        self.lifecycle.deactivate_account.side_effect = self.deactivate
        await self.flow.resume_pending()
        for _ in range(2):
            self.assertEqual(await self.post("execute", {"credential":self.credential}), (200, {"state":"complete"}))
        self.assertEqual(self.lifecycle.deactivate_account.await_count, 2)
        self.assertFalse(self.accounts[self.mxid(self.other)].is_deactivated)
        backup = self.state.export_closures()
        self.assertEqual(len(backup), 1)
        self.assertNotIn(self.credential, json.dumps(backup))
        self.assertNotIn(self.email, json.dumps(backup))
        self.assertNotIn(login.code, json.dumps(backup))
        replacement = EmailState(Path(self.root) / "replacement", b"z"*32, self.state.identity_secret)
        replacement.import_closures(backup)
        self.assertEqual(replacement.lookup_credential(self.credential), (self.localpart, "complete"))
        with self.assertRaises(AccountClosed):
            replacement.issue(self.email,"192.0.2.18")
        with sqlite3.connect(replacement.database) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM challenges").fetchone(), (0,))

    async def test_backup_omits_armed_grants_and_rejects_untrusted_fields(self):
        await self.arm()
        self.assertEqual(self.state.export_closures(), [])
        with self.assertRaises(ValueError):
            self.state.import_closures([[self.other, "00"*32, "armed"]])
        with self.assertRaises(SynapseError):
            await self.post("execute", {"credential":self.credential,"user_id":self.mxid(self.other)})
        with self.assertRaises(SynapseError):
            await self.post("execute", {"credential":"012345"})
        self.lifecycle.deactivate_account.assert_not_awaited()

    async def test_unrelated_or_deactivated_account_is_never_reregistered(self):
        self.accounts[self.mxid(self.localpart)].is_deactivated = True
        code = self.state.issue(self.email, "192.0.2.1")
        self.state.set_delivery(code.id, True)
        self.api.check_user_exists = AsyncMock()
        self.api.register_user = AsyncMock()
        self.api.create_login_token = AsyncMock()
        with self.assertRaises(SynapseError):
            await VerifyCode(self.module)._async_render_POST(self.req({"challenge_id":code.id, "code":code.code}))
        self.api.register_user.assert_not_awaited()
        self.api.create_login_token.assert_not_awaited()
