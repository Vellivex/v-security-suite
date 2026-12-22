# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic contact directory policy, races and recovery with a real private SQLite file."""
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from io import BytesIO
import json
from pathlib import Path
import secrets
import sqlite3
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from synapse.api.errors import Codes, SynapseError
from synapse.types import UserID, create_requester

from vellivex_contact_state import ContactChanged, ContactClosed, ContactLimit, NameUnavailable, username
from vellivex_contacts import BASE, ContactDirectory, LIMITS
from vellivex_email_state import EmailState
from vellivex_erasure import AccountErasure


class Fixture:
    def setUp(self):
        self.directory = Path(self.enterContext(TemporaryDirectory()))
        self.now = 100000
        self.state = self.broker()
        self.contacts = self.state.contacts
        self.owner = self.state.localpart_for("first@example.test")
        self.other = self.state.localpart_for("second@example.test")

    def broker(self, name="broker", identity=b"i"*32):
        return EmailState(self.directory / name, b"a"*32, identity, now=lambda: self.now)


class ContactStorage(Fixture, unittest.TestCase):
    def test_normalization_has_only_one_ascii_representation(self):
        self.assertEqual(username("MiXeD_123"), "mixed_123")
        self.assertEqual(username("a"*32), "a"*32)
        for invalid in (None, False, 999, [], {}, "ab", "a"*33, "vx_123", "VX_NAME", "éva", "Key",
                        "Name ", " a_name", "name\n", "na\x00me", "@nick", "_nick", "2name", "a.b", "name%"):
            with self.assertRaises(ValueError):
                username(invalid)
        for service in ("AdMin", "system", "SUPPORT", "vellivex_help"):
            with self.assertRaises(NameUnavailable):
                self.contacts.change(self.owner, 0, "username", service)

    def test_simultaneous_case_variants_and_same_revision_updates_are_atomic(self):
        def claim(owner):
            try:
                self.contacts.change(owner, 0, "username", "Contact" if owner == self.owner else "CONTACT")
                return owner
            except NameUnavailable:
                return None

        def rotate(owner):
            try:
                return self.contacts.change(owner, 1, "link", "reset")["token"]
            except ContactChanged:
                return None

        with ThreadPoolExecutor(2) as pool:
            winners = [value for value in pool.map(claim, (self.owner, self.other)) if value]
            self.assertEqual(len(winners), 1)
            winner = winners[0]
            self.assertEqual(self.contacts.resolve(self.owner, "username", "contact"), winner)
            issued = [value for value in pool.map(rotate, (winner, winner)) if value]
            self.assertEqual(len(issued), 1)
            self.assertEqual(self.contacts.resolve(self.owner, "token", issued[0]), winner)
            self.assertEqual(self.contacts.read(winner)["revision"], 2)

    def test_restarted_server_retains_exact_claims_and_only_a_token_digest(self):
        self.contacts.change(self.owner, 0, "username", "first_name")
        token = self.contacts.change(self.owner, 1, "link", "reset")["token"]
        self.contacts.change(self.owner, 2, "username", None)
        reopened = self.broker().contacts
        self.assertIsNone(reopened.resolve(self.other, "username", "first_name"))
        self.assertEqual(reopened.resolve(self.other, "token", token), self.owner)
        self.assertEqual(set(reopened.read(self.owner)), {"username", "link_active", "revision"})
        self.assertTrue(all(token.encode() not in p.read_bytes() for p in self.directory.iterdir()))
        with self.assertRaises(NameUnavailable):
            reopened.change(self.other, 0, "username", "First_Name")
        reopened.change(self.owner, 3, "username", "FIRST_NAME")
        with patch("vellivex_contact_state.secrets.token_urlsafe", return_value=token):
            with self.assertRaises(ContactLimit):
                reopened.change(self.other, 0, "link", "reset")
        self.assertEqual(reopened.read(self.other)["revision"], 0)
        self.assertEqual(reopened.resolve(self.other, "token", token), self.owner)

    def test_bulk_claim_budget_survives_restart_without_preventing_removal_or_revocation(self):
        for i in range(10):
            self.contacts.change(self.owner, i, "username", f"alias_{i}")
        contacts = self.broker().contacts
        with self.assertRaises(ContactLimit):
            contacts.change(self.owner, 10, "username", "new_name")
        contacts.change(self.owner, 10, "username", "alias_3")
        contacts.change(self.owner, 11, "username", None)
        contacts.change(self.owner, 12, "link", "reset")
        contacts.change(self.owner, 13, "link", "revoke")
        self.now += 86400
        contacts.change(self.owner, 14, "username", "new_name")

    def test_direct_emergency_and_restored_closures_atomically_remove_identifiers(self):
        for i, action in enumerate(("close", "enroll", "restore")):
            email = f"closing{i}@example.test"
            owner = self.state.localpart_for(email)
            name = f"retired_{i}"
            self.contacts.change(owner, 0, "username", name)
            token = self.contacts.change(owner, 1, "link", "reset")["token"]
            if action == "restore":
                self.state.import_closures([[owner, "ab"*32, "complete"]])
            else:
                instruction = self.state.issue(email, "192.0.2.10", action, "test-device")
                self.state.set_delivery(instruction.id, True)
                receipt = secrets.token_urlsafe(32)
                result = self.state.confirm_erasure(owner, "test-device", action, instruction.id,
                                                    instruction.code, receipt)
                if action == "enroll":
                    self.assertEqual(result, "armed")
                    self.assertTrue(self.contacts.read(owner)["link_active"])
                    self.assertEqual(self.state.request_erasure(owner, receipt), "pending")
                else:
                    self.assertEqual(result, "pending")
            self.assertIsNone(self.contacts.resolve(self.other, "username", name))
            self.assertIsNone(self.contacts.resolve(self.other, "token", token))
            with self.assertRaises(ContactClosed):
                self.contacts.change(owner, 2, "link", "reset")
            with self.assertRaises(ContactClosed):
                self.contacts.resolve(owner, "username", name)
            with self.assertRaises(NameUnavailable):
                self.contacts.change(self.other, 0, "username", name)
            saved = json.dumps(self.contacts.export_names())
            self.assertNotIn(owner, saved)
            self.assertNotIn(name, saved)

    def test_backup_includes_no_capabilities_and_never_reactivates_an_old_handle(self):
        self.contacts.change(self.owner, 0, "username", "earlier")
        link = self.contacts.change(self.owner, 1, "link", "reset")["token"]
        previous = self.contacts.export_names()
        self.contacts.change(self.owner, 2, "username", "recent")
        current = self.contacts.export_names()
        restored = self.broker("restored").contacts
        saved = json.dumps(current)
        self.assertNotIn("earlier", saved)
        self.assertNotIn(link, saved)
        self.assertNotIn(self.contacts._token_tag(link).hex(), saved)
        with self.assertRaises(ValueError):
            restored.restore_names(previous, current)
        with self.assertRaises(ValueError):
            self.broker("other", b"z"*32).contacts.restore_names(current, previous)
        for corrupt in ({}, {**current, "tokens": []}, {**current, "claims": []},
                        {**current, "profiles": [[self.owner, "recent", False]]},
                        {**current, "profiles": [[self.other, "recent", 4]]},
                        {**current, "claims": current["claims"] * 2}):
            with self.assertRaises(ValueError):
                restored.restore_names(corrupt, previous)
        modified = deepcopy(current)
        modified["profiles"][0][2] = 2
        with self.assertRaises(ValueError):
            restored.restore_names(modified, previous)
        restored.restore_names(current, previous)
        self.assertIsNone(restored.resolve(self.other, "token", link))
        self.assertIsNone(restored.resolve(self.other, "username", "earlier"))
        self.assertEqual(restored.resolve(self.other, "username", "recent"), self.owner)
        self.assertEqual(restored.read(self.owner), {"revision": 4, "username": "recent", "link_active": False})
        with self.assertRaises(NameUnavailable):
            restored.change(self.other, 0, "username", "earlier")


class ContactEndpoints(Fixture, unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        super().setUp()
        self.accounts = {}
        self.routes = {}
        for localpart in (self.owner, self.other):
            uid = self.mxid(localpart)
            self.accounts[uid] = SimpleNamespace(user_id=UserID.from_string(uid), is_guest=False, is_admin=False,
                                                  appservice_id=None, user_type=None, is_deactivated=False, locked=False,
                                                  suspended=False, approved=True, is_shadow_banned=False)
        self.validity = SimpleNamespace(is_user_expired=AsyncMock(return_value=False))

        async def run(function, *args):
            return function(*args)

        self.api = SimpleNamespace(
            _hs=SimpleNamespace(get_account_validity_handler=lambda: self.validity),
            get_user_by_req=AsyncMock(side_effect=lambda request: request.identity),
            get_userinfo_by_id=AsyncMock(side_effect=self.accounts.get),
            get_qualified_user_id=self.mxid, defer_to_thread=run,
            is_mine=lambda user: user.domain == "chat.example.test",
            register_web_resource=self.routes.__setitem__, register_third_party_rules_callbacks=Mock())
        module = SimpleNamespace(state=self.state, api=self.api, erasure=AccountErasure)
        self.service = ContactDirectory(module, now=lambda: self.now)

    @staticmethod
    def mxid(owner):
        return f"@{owner}:chat.example.test"

    def request(self, body, *, owner=None, device="phone", address="192.0.2.21", **kwargs):
        user = create_requester(self.mxid(owner or self.owner), device_id=device, access_token_id=17, **kwargs)
        return SimpleNamespace(identity=user, args={}, getHeader=lambda _: "application/json", setHeader=Mock(),
                               getClientAddress=lambda: SimpleNamespace(host=address),
                               content=BytesIO(body if type(body) is bytes else json.dumps(body).encode()))

    async def post(self, op, body, **kwargs):
        req = self.request(body, **kwargs)
        try:
            return await self.routes[BASE + op]._async_render_POST(req)
        finally:
            req.setHeader.assert_any_call(b"Cache-Control", b"no-store")

    async def error(self, code, op, body, **kwargs):
        with self.assertRaises(SynapseError) as error:
            await self.post(op, body, **kwargs)
        self.assertEqual(code, error.exception.code)
        return error.exception

    async def test_only_exact_owner_operated_routes_and_single_field_lookups(self):
        self.assertEqual(set(self.routes), {BASE + op for op in ("self", "username", "link", "resolve")})
        profile = {"username": "example_name", "revision": 1, "user_id": self.mxid(self.owner), "link_active": False}
        self.assertEqual(await self.post("username", {"username": "Example_Name", "revision": 0}), (200, profile))
        self.assertEqual(await self.post("self", {}, device="two"), (200, profile))
        unavailable = await self.error(409, "username", {"username": "example_name", "revision": 0}, owner=self.other)
        self.assertEqual(unavailable.errcode, Codes.USER_IN_USE)
        stale = await self.error(409, "link", {"action": "reset", "revision": 0})
        self.assertEqual(stale.errcode, "M_CONFLICT")
        issued = (await self.post("link", {"action": "reset", "revision": 1}))[1]
        self.assertEqual(len(issued["token"]), 43)
        self.assertNotIn("token", (await self.post("self", {}))[1])
        for lookup in ({"username": "EXAMPLE_name"}, {"token": issued["token"]}):
            self.assertEqual(await self.post("resolve", lookup, owner=self.other), (200, {"user_id": profile["user_id"]}))
        failure = await self.error(404, "resolve", {"username": "private_name"}, owner=self.other)
        self.assertEqual(failure.errcode, Codes.NOT_FOUND)
        self.assertNotIn("private_name", str(failure))
        self.assertNotIn(profile["user_id"], str(failure))

    async def test_malformed_duplicate_oversized_and_ambiguous_fields_are_rejected(self):
        for invalid in ([], {}, {"prefix": "abc"}, {"username": None}, {"token": "a" * 43},
                        {"username": "valid", "token": "A" * 43}, b'{"username":"here","username":"other"}',
                        b'{"username":"\xff"}', {"username": "vx_someone"}, {"username": "＊"}):
            await self.error(400, "resolve", invalid)
        await self.error(413, "self", b" "*1025)
        await self.error(400, "self", {"user_id": self.mxid(self.other)})
        await self.error(400, "username", {"username": "suggestion", "revision": False})
        await self.error(400, "username", {"username": "suggestion", "revision": -1})
        await self.error(400, "link", {"action": "reset", "token": "A"*43, "revision": 0})
        await self.error(400, "link", {"action": "revoke"})
        for field, value in (("args", {b"token": [b"ignored"]}), ("getHeader", lambda _: "text/plain")):
            req = self.request({})
            setattr(req, field, value)
            with self.assertRaises(SynapseError):
                await self.routes[BASE + "self"]._async_render_POST(req)
        self.assertEqual(self.contacts.read(self.owner)["revision"], 0)

    async def test_device_ownership_and_local_identity_are_required(self):
        await self.error(403, "self", {}, device=None)
        await self.error(403, "self", {}, owner="other")
        await self.error(403, "self", {}, is_guest=True)
        await self.error(403, "self", {}, authenticated_entity=self.mxid(self.other))
        req = self.request({})
        req.identity = create_requester(f"@{self.owner}:outside.example", device_id="device", access_token_id=1)
        with self.assertRaises(SynapseError):
            await self.routes[BASE + "self"]._async_render_POST(req)
        self.contacts.change(self.owner, 0, "username", "sample")
        account = self.accounts[self.mxid(self.owner)]
        for field in ("is_admin", "locked", "suspended", "is_deactivated", "is_guest", "is_shadow_banned", "approved"):
            setattr(account, field, field != "approved")
            await self.error(403, "self", {})
            await self.error(404, "resolve", {"username": "sample"}, owner=self.other)
            setattr(account, field, field == "approved")
        account.user_id = UserID.from_string(self.mxid(self.other))
        await self.error(403, "self", {})
        await self.error(404, "resolve", {"username": "sample"}, owner=self.other)

    async def test_native_deactivation_forgets_capability_and_requires_new_opt_in(self):
        self.contacts.change(self.owner, 0, "username", "original")
        token = self.contacts.change(self.owner, 1, "link", "reset")["token"]
        callback = self.api.register_third_party_rules_callbacks.call_args.kwargs["on_user_deactivation_status_changed"]
        await callback(f"@{self.owner}:foreign.example", True, True)
        self.assertTrue(self.contacts.read(self.owner)["link_active"])
        await callback(self.mxid(self.owner), True, False)
        await callback(self.mxid(self.owner), False, True)
        self.assertEqual(self.contacts.read(self.owner), {"username": None, "link_active": False, "revision": 3})
        await self.error(404, "resolve", {"username": "original"}, owner=self.other)
        await self.error(404, "resolve", {"token": token}, owner=self.other)

    async def test_link_revoked_during_async_account_check_cannot_complete(self):
        token = self.contacts.change(self.owner, 0, "link", "reset")["token"]

        async def revoke(uid):
            if uid == self.mxid(self.owner):
                self.contacts.change(self.owner, 1, "link", "revoke")
            return self.accounts[uid]

        self.api.get_userinfo_by_id.side_effect = revoke
        failure = await self.error(404, "resolve", {"token": token}, owner=self.other)
        self.assertNotIn(token, str(failure))

    async def test_account_limit_shared_across_devices_and_addresses_but_separate_from_revocation(self):
        self.contacts.change(self.owner, 0, "link", "reset")
        for i in range(LIMITS["resolve"]):
            await self.error(404, "resolve", {"username": "missing"}, device=str(i), address=f"192.0.2.{i}")
        await self.error(429, "resolve", {"username": "missing"}, device="another")
        await self.post("link", {"action": "revoke", "revision": 1})
        self.now += 60
        await self.error(404, "resolve", {"username": "missing"})
        for _ in range(4 * LIMITS["link"]):
            await self.error(400, "link", {})
        await self.error(429, "link", {"action": "reset", "revision": 2})

    async def test_database_errors_do_not_expose_request_values(self):
        with patch.object(self.contacts, "resolve", side_effect=sqlite3.OperationalError("private_name")):
            error = await self.error(503, "resolve", {"username": "private_name"})
            self.assertNotIn("private_name", str(error))


if __name__ == "__main__":
    unittest.main()
