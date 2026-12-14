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

from synapse.module_api.errors import ConfigError
from vellivex_email_auth import EmailCodeModule, VerifyCode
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
                                                              is_deactivated=False, user_type=None, creation_ts=123)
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
                                      ultra_erasure_accounts=set(),
                                      requests=AddressBudget(), verifications=AddressBudget(), invited_localparts=None,
                                      mail_slots=SimpleNamespace(acquire=AsyncMock(), release=Mock()))
        self.module.billing = Mock()
        self.module.billing.act.return_value = {"state": "active"}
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

    async def test_account_scoped_view_once_resource(self):
        from vellivex_email_auth import ViewOnceResource
        self.module.erasure = self.flow
        resource = ViewOnceResource(self.module)
        async def send(body, **args):
            return await resource._async_render_POST(self.req(body, **args))
        status, body = await send({"action": "epoch"})
        self.assertEqual(status, 200)
        claim = {"action": "claim", "epoch": body["epoch"], "token": "a" * 43}
        self.assertEqual((200, {"granted": True}), await send(claim, device="primary"))
        self.assertEqual((200, {"granted": False}), await send(claim, device="linked"))
        with self.assertRaises(SynapseError):
            await send(claim, device=None)
        with self.assertRaises(SynapseError):
            await send(dict(claim, owner=self.other))
        self.accounts[self.mxid(self.localpart)].is_deactivated = True
        with self.assertRaises(SynapseError):
            await send({"action": "epoch"})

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

    async def test_free_voluntary_closure_requires_fresh_device_bound_consent_and_commits_online(self):
        self.module.billing.act.side_effect = AssertionError("Voluntary closure cannot depend on membership")
        receipt = secrets.token_urlsafe(32)
        with self.assertRaises(SynapseError):
            await self.post("execute", {"credential": receipt})
        challenge = await self.challenge("close")
        body = {**challenge, "credential": receipt}
        for candidate, device in (({**body, "action": "enroll"}, "phone"), (body, "different"),
                                  ({**body, "code": "00000000" if body["code"] != "00000000" else "11111111"}, "phone")):
            with self.assertRaises(SynapseError):
                await self.post("confirm", candidate, device=device)
        self.assertEqual(self.state.erasure_status(self.localpart), "unarmed")
        self.lifecycle.deactivate_account.assert_not_awaited()
        self.assertEqual(await self.post("confirm", body), (200, {"state": "pending"}))
        self.assertEqual(await self.post("execute", {"credential": receipt}), (200, {"state": "complete"}))
        self.assertFalse(self.accounts[self.mxid(self.other)].is_deactivated)

    async def test_upload_scope_requires_separate_account_device_and_email_consent(self):
        action = "close_with_uploads"
        with self.assertRaises(SynapseError):
            await self.challenge(action)
        self.module.ultra_erasure_accounts.add(self.localpart)
        self.assertTrue((await self.post("status", {}))[1]["upload_erasure_preview"])
        self.assertNotIn("upload_erasure_preview", (await self.post("status", {}, owner=self.other))[1])
        regular = {**await self.challenge("close"), "credential": self.credential}
        with self.assertRaises(SynapseError):
            await self.post("confirm", {**regular, "action": action})
        request = {**await self.challenge(action), "credential": self.credential}
        with self.assertRaises(SynapseError):
            await self.post("confirm", regular)
        for change in ({"device": "linked"}, {"owner": self.other}):
            with self.assertRaises(SynapseError):
                await self.post("confirm", request, **change)
        self.module.ultra_erasure_accounts.clear()
        with self.assertRaises(SynapseError):
            await self.post("confirm", request)
        self.assertFalse(self.state.erases_uploads(self.localpart))
        self.lifecycle.deactivate_account.assert_not_awaited()

    async def test_upload_cleanup_retries_and_restores_only_explicit_scope(self):
        self.module.ultra_erasure_accounts.add(self.localpart)
        repo = SimpleNamespace(media_storage=SimpleNamespace(storage_providers=[], local_provider=object()))
        self.api._hs.get_media_repository = lambda: repo
        self.flow.remove_owner_uploads = AsyncMock(side_effect=[False, True, True])
        request = {**await self.challenge("close_with_uploads"), "credential": self.credential}
        self.assertEqual(await self.post("confirm", request), (200, {"state": "pending"}))
        self.assertEqual(await self.post("execute", {"credential": self.credential}), (202, {"state": "pending"}))
        self.module.ultra_erasure_accounts.clear()
        self.now += 61
        self.assertEqual(await self.post("execute", {"credential": self.credential}), (200, {"state": "complete"}))
        await self.flow.resume_pending()
        self.assertEqual([call.args for call in self.flow.remove_owner_uploads.await_args_list],
                         [(self.mxid(self.localpart),)] * 3)
        rows = self.state.export_closures()
        restored = EmailState(Path(self.root) / "restore", b"z"*32, self.state.identity_secret)
        restored.import_closures(rows)
        self.assertTrue(restored.erases_uploads(self.localpart))
        self.assertFalse(restored.erases_uploads(self.other))
        self.assertEqual(restored.lookup_credential(self.credential), (self.localpart, "pending"))

    async def test_extra_storage_provider_cannot_report_a_successful_local_purge(self):
        self.module.ultra_erasure_accounts.add(self.localpart)
        self.api._hs.get_media_repository = lambda: SimpleNamespace(
            media_storage=SimpleNamespace(storage_providers=[object()], local_provider=object()))
        payload = {**await self.challenge("close_with_uploads"), "credential": self.credential}
        await self.post("confirm", payload)
        self.assertEqual(await self.post("execute", {"credential": self.credential}), (202, {"state": "pending"}))
        self.lifecycle.deactivate_account.assert_not_awaited()

    async def test_native_media_removal_clears_owner_files_and_thumbnails_only(self):
        from synapse.media.filepath import MediaFilePaths
        from synapse.media.media_repository import MediaRepository

        owner, peer = self.mxid(self.localpart), self.mxid(self.other)
        paths = MediaFilePaths(self.root)
        rows = {}
        for media_id, subject in (("abcdnativeOwner", owner), ("efghnativePeer", peer)):
            rows[media_id] = SimpleNamespace(user_id=subject, media_id=media_id, url_cache=None)
            path = Path(paths.local_media_filepath(media_id))
            path.parent.mkdir(parents=True)
            path.write_bytes(b"synthetic upload")
            thumbs = Path(paths.local_media_thumbnail_dir(media_id))
            thumbs.mkdir(parents=True)
            (thumbs / "preview").write_bytes(b"synthetic thumbnail")

        async def page(start, limit, user_id):
            self.assertEqual(user_id, owner)
            results = [item for item in rows.values() if item.user_id == user_id]
            return results[start:start + limit], len(results)

        repo = object.__new__(MediaRepository)
        repo.server_name = "example.test"
        repo.filepaths = paths
        repo.media_storage = SimpleNamespace(storage_providers=[], local_provider=object())
        repo.store = SimpleNamespace(get_local_media_by_user_paginate=page, delete_url_cache=AsyncMock(),
                                     delete_url_cache_media=AsyncMock(),
                                     delete_remote_media=AsyncMock(side_effect=lambda origin, media_id: rows.pop(media_id)))
        self.api._hs.get_media_repository = lambda: repo
        self.assertFalse(await self.flow.remove_owner_uploads(owner))
        self.accounts[owner].is_deactivated = True
        self.assertTrue(await self.flow.remove_owner_uploads(owner))
        self.assertTrue(await self.flow.remove_owner_uploads(owner))
        self.assertEqual(set(rows), {"efghnativePeer"})
        self.assertFalse(Path(paths.local_media_filepath("abcdnativeOwner")).exists())
        self.assertFalse(Path(paths.local_media_thumbnail_dir("abcdnativeOwner")).exists())
        self.assertEqual(Path(paths.local_media_filepath("efghnativePeer")).read_bytes(), b"synthetic upload")
        self.assertEqual((Path(paths.local_media_thumbnail_dir("efghnativePeer")) / "preview").read_bytes(),
                         b"synthetic thumbnail")

    async def test_voluntary_closure_honours_an_earlier_offline_emergency_receipt_after_restore(self):
        await self.arm()
        receipt = secrets.token_urlsafe(32)
        self.lifecycle.deactivate_account.side_effect = RuntimeError("temporary failure")
        await self.post("confirm", {**await self.challenge("close"), "credential": receipt})
        self.assertEqual(self.state.lookup_credential(self.credential), (self.localpart, "pending"))
        replacement = EmailState(Path(self.root) / "replacement", b"z"*32, self.state.identity_secret)
        replacement.import_closures(self.state.export_closures())
        for secret in (receipt, self.credential):
            self.assertEqual(replacement.lookup_credential(secret), (self.localpart, "pending"))
        self.now += 61
        self.lifecycle.deactivate_account.side_effect = self.deactivate
        for secret in (receipt, self.credential):
            self.assertEqual(await self.post("execute", {"credential": secret}), (200, {"state": "complete"}))

    async def test_standard_cannot_enroll_or_finish_a_previously_requested_setup(self):
        for state in ("available", "pending", "unavailable"):
            self.module.billing.act.return_value = {"state": state}
            with self.assertRaises(SynapseError):
                await self.post("request", {"email": self.email, "action": "enroll"})
        self.mailer.send.assert_not_called()
        self.module.billing.act.return_value = {"state": "active", "complimentary": True}
        challenge = await self.challenge("enroll")
        self.module.billing.act.return_value = {"state": "available"}
        with self.assertRaises(SynapseError):
            await self.post("confirm", {**challenge, "credential": self.credential})
        self.assertIsNone(self.state.lookup_credential(self.credential))

    async def test_revocation_and_authorized_handoff_survive_expiry(self):
        await self.arm()
        self.module.billing.act.side_effect = RuntimeError("provider offline")
        self.assertEqual((await self.post("confirm", await self.challenge("revoke")))[1], {"state": "unarmed"})
        self.module.billing.act.side_effect = None
        await self.arm()
        self.module.billing.act.side_effect = RuntimeError("provider offline")
        self.assertEqual(await self.post("execute", {"credential": self.credential}), (200, {"state": "complete"}))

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
        self.assertEqual(replacement.lookup_credential(self.credential), (self.localpart, "pending"))
        with self.assertRaisesRegex(ConfigError, "reconcil|Reconcile"):
            EmailCodeModule({"state": replacement}, self.api)
        restored_flow = AccountErasure(SimpleNamespace(api=self.api, state=replacement, dev=True), offline=True)
        self.lifecycle.deactivate_account.side_effect = RuntimeError("temporary recovery failure")
        with self.assertRaises(RuntimeError):
            await restored_flow.reconcile_restored()
        self.assertEqual(replacement.restored_closures(), [self.localpart])
        self.assertEqual(replacement.export_closures(), backup)
        self.lifecycle.deactivate_account.side_effect = self.deactivate
        await restored_flow.reconcile_restored()
        self.assertEqual(replacement.lookup_credential(self.credential), (self.localpart, "complete"))
        self.assertEqual(replacement.restored_closures(), [])
        self.assertFalse(self.accounts[self.mxid(self.other)].is_deactivated)
        with self.assertRaises(AccountClosed):
            replacement.issue(self.email,"192.0.2.18")
        with sqlite3.connect(replacement.database) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM challenges").fetchone(), (0,))

    async def test_recovery_handles_multiple_batches_of_accounts_created_after_the_snapshot(self):
        restored = EmailState(Path(self.root) / "restored", b"z"*32, self.state.identity_secret)
        rows = [[restored.localpart_for(f"later-{n}@example.test"), secrets.token_hex(32), "complete"] for n in range(19)]
        restored.import_closures(rows)
        self.assertFalse(restored.pending_erasures())
        pool = SimpleNamespace(simple_select_one_onecol=AsyncMock(return_value=None))
        self.api._hs.get_datastores = lambda: SimpleNamespace(main=SimpleNamespace(db_pool=pool))
        flow = AccountErasure(SimpleNamespace(api=self.api, state=restored, dev=True), offline=True)
        pool.simple_select_one_onecol.return_value = "unreconciled"
        with self.assertRaisesRegex(RuntimeError, "restored data"):
            await flow.reconcile_restored()
        self.assertTrue(restored.restored_closures())
        pool.simple_select_one_onecol.return_value = None
        await flow.reconcile_restored()
        self.assertFalse(restored.restored_closures())
        self.assertEqual(sorted(restored.export_closures()), sorted(rows))
        self.lifecycle.deactivate_account.assert_not_awaited()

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
