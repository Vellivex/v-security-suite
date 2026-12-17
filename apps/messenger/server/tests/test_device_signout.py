# SPDX-License-Identifier: GPL-3.0-or-later
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from synapse.api.errors import SynapseError
from vellivex_email_auth import DeviceSignOut
from vellivex_email_state import AddressBudget, CODE_TTL, EmailState, MAX_ATTEMPTS


class DeviceSignOutTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.now = 2_000_000
        self.state = EmailState(Path(directory.name) / "devices.sqlite", b"o" * 32, b"i" * 32, now=lambda: self.now)
        self.email = "owner@example.test"
        localpart = self.state.localpart_for(self.email)
        self.user = f"@{localpart}:messenger.example.test"
        self.owner = SimpleNamespace(user=SimpleNamespace(localpart=localpart, to_string=lambda: self.user),
                                     device_id="ORIGINAL", access_token_id=17)
        self.devices = SimpleNamespace(get_device=AsyncMock(), delete_devices=AsyncMock())
        self.sent = []

        async def dispatch(function, *args):
            return function(*args)

        module = SimpleNamespace(
            dev=True, state=self.state, requests=AddressBudget(), verifications=AddressBudget(),
            mail_slots=SimpleNamespace(acquire=AsyncMock(), release=Mock()),
            mailer=SimpleNamespace(send=lambda email, challenge: self.sent.append((email, challenge))),
            api=SimpleNamespace(_hs=SimpleNamespace(get_device_handler=lambda: self.devices), defer_to_thread=dispatch),
            erasure=SimpleNamespace(owner=AsyncMock(return_value=self.owner)))
        self.start = DeviceSignOut(module, confirm=False)
        self.confirm = DeviceSignOut(module, confirm=True)

    @staticmethod
    def post(resource, **fields):
        request = SimpleNamespace(args={}, content=BytesIO(json.dumps(fields).encode()),
                                  getHeader=lambda name: "application/json", setHeader=Mock(),
                                  getClientAddress=lambda: SimpleNamespace(host="192.0.2.1"))
        return resource._async_render_POST(request)

    async def test_requires_own_target_and_fresh_challenge_bound_to_owner_session_and_device(self):
        for invalid in ("ORIGINAL", "", None, "new\ndevice", 1, "x" * 257):
            with self.assertRaises(SynapseError):
                await self.post(self.start, device_id=invalid, email=self.email)
        with self.assertRaises(SynapseError):
            await self.post(self.start, device_id="SECOND", email="other@example.test")
        self.assertFalse(self.sent)
        code, response = await self.post(self.start, device_id="SECOND", email=self.email)
        address, challenge = self.sent[0]
        self.assertEqual((code, response, address, challenge.purpose),
                         (200, {"challenge_id": challenge.id}, self.email, "device_logout"))
        self.assertIsNone(self.state.consume(challenge.id, challenge.code))
        proof = {"code": challenge.code, "challenge_id": challenge.id}
        for requester, token, target in (("ORIGINAL", 17, "THIRD"), ("OTHER", 17, "SECOND"), ("ORIGINAL", 99, "SECOND")):
            self.owner.device_id, self.owner.access_token_id = requester, token
            with self.assertRaises(SynapseError):
                await self.post(self.confirm, device_id=target, **proof)
        self.devices.delete_devices.assert_not_awaited()
        self.owner.access_token_id = 17
        self.assertEqual(await self.post(self.confirm, device_id="SECOND", **proof), (200, {"removed": "SECOND"}))
        self.devices.get_device.assert_awaited_with(self.user, "SECOND")
        with self.assertRaises(SynapseError):
            await self.post(self.confirm, device_id="SECOND", **proof)
        self.devices.delete_devices.assert_awaited_once_with(self.user, ["SECOND"])

    async def test_expiry_and_attempt_limits(self):
        for expire in (True, False):
            await self.post(self.start, device_id="SECOND", email=self.email)
            _, challenge = self.sent[-1]
            if expire:
                self.now += CODE_TTL
            else:
                wrong = "11111111" if challenge.code == "00000000" else "00000000"
                for _ in range(MAX_ATTEMPTS):
                    with self.assertRaises(SynapseError):
                        await self.post(self.confirm, device_id="SECOND", challenge_id=challenge.id, code=wrong)
            with self.assertRaises(SynapseError):
                await self.post(self.confirm, device_id="SECOND", challenge_id=challenge.id, code=challenge.code)
        self.devices.delete_devices.assert_not_awaited()

    def test_racing_confirmations_can_remove_only_once(self):
        localpart = self.owner.user.localpart
        challenge = self.state.issue(self.email, "192.0.2.1", "device_logout", "binding")
        self.state.set_delivery(challenge.id, True)
        def confirm(_):
            return self.state.consume_device_logout(localpart, "binding", challenge.id, challenge.code)
        with ThreadPoolExecutor(5) as pool:
            self.assertEqual(1, sum(pool.map(confirm, range(10))))
