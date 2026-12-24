# SPDX-License-Identifier: GPL-3.0-or-later
"""Authenticated, separately consented profile retirement. Disabled unless explicitly provisioned."""
import logging
import secrets

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource

from vellivex_email_auth import admit, deliver_challenge, require_fields
from vellivex_email_state import AccountClosed, AddressBudget, InvalidEmail, RateLimited, normalize_email
from vellivex_erasure import BASE, deny

logger = logging.getLogger(__name__)
PREFIX = BASE + "replace-v1/"
CONSENT = "retire_profile_keep_email_and_billing_v1"


class ReplacementService:
    def __init__(self, module):
        self.module = module
        self.api = module.api
        self.run = self.api.defer_to_thread
        self.ledger = module.state.profiles
        self.inflight = set()
        self.budget = AddressBudget(per_address=20, total=120)
        for name in ("request", "confirm", "status"):
            self.api.register_web_resource(PREFIX + name, ReplacementResource(self, name))
        self.api.looping_background_call(self.resume, 60_000, desc="vellivex_replace_profile")

    async def owner(self, request):
        owner = await self.module.erasure.owner(request)
        user = owner.user.to_string()
        info = await self.api.get_userinfo_by_id(user)
        localpart = owner.user.localpart
        if (not self.module.erasure.regular_account(info) or info.is_deactivated
                or not await self.run(self.ledger.eligible, localpart)):
            raise deny()
        binding = await self.run(self.ledger.binding, localpart, info.creation_ts,
                                 owner.device_id, owner.access_token_id)
        return user, localpart, info.creation_ts, binding

    def access(self, user, registered):
        billing = self.module.billing
        if billing.db.with_name("hardened-restore-review").exists():
            raise deny()
        payer, original_ts = self.ledger.billing_owner(user, registered)
        status = billing._act(user, "status", original_ts, payer, fresh=True)
        if status.get("state") != "active" or not status.get("entitlement"):
            raise deny()

    async def request(self, request, body):
        user, localpart, registered, binding = await self.owner(request)
        try:
            email = normalize_email(body["email"])
        except InvalidEmail:
            raise deny() from None
        if ((self.module.dev and not email.endswith("@example.test")) or
                (self.module.invited_emails is not None and email not in self.module.invited_emails) or
                await self.run(self.module.state.localpart_for, email) != localpart):
            raise deny()
        address = admit(request, self.module.requests)
        await self.run(self.access, user, registered)
        try:
            challenge = await self.run(self.module.state.issue, email, address, "replace_v1", binding)
        except RateLimited:
            raise SynapseError(429, "Try again later.", Codes.LIMIT_EXCEEDED) from None
        except AccountClosed:
            raise deny() from None
        return await deliver_challenge(self.module, email, challenge)

    def commit(self, user, localpart, registered, binding, body, target):
        with self.ledger.lock:
            self.access(user, registered)
            return self.ledger.begin(localpart, registered, binding, body["challenge_id"],
                                     body["code"], body["credential"], target)

    async def confirm(self, request, body):
        if body["consent"] != CONSENT:
            raise deny()
        user, localpart, registered, binding = await self.owner(request)
        target = "vx_" + secrets.token_hex(16)
        if await self.api.check_user_exists(self.api.get_qualified_user_id(target)):
            raise deny()
        if not await self.run(self.commit, user, localpart, registered, binding, body, target):
            raise deny()
        # From this point only the journal controls the operation. An interrupted
        # request can never reactivate its old account or cause another retirement.
        await self.resume(localpart)
        return await self.status(request, body)

    async def status(self, request, body):
        result = await self.run(self.ledger.status, body["credential"])
        if not result:
            raise deny()
        return (200 if result == "complete" else 202), {"profile_replacement": 1, "state": result}

    async def resume(self, localpart=None):
        for row in await self.run(self.ledger.pending):
            if (localpart and localpart != row.old) or row.old in self.inflight:
                continue
            self.inflight.add(row.old)
            try:
                await self.finish(row)
            except Exception as error:
                logger.warning("Profile retirement remains pending (%s)", type(error).__name__)
            finally:
                self.inflight.discard(row.old)

    async def finish(self, row):
        erasure = self.module.erasure
        old = self.api.get_qualified_user_id(row.old)
        target = self.api.get_qualified_user_id(row.target)
        info = await self.api.get_userinfo_by_id(old)
        if not erasure.regular_account(info) or info.creation_ts != row.old_ts:
            raise deny()
        if row.stage == "pending":
            # Deliberately refuse to adopt an unverified existing identity, even if a
            # previous registration succeeded and died before recording its outcome.
            if info.is_deactivated or await self.api.check_user_exists(target):
                raise deny()
            if await self.api.register_user(row.target) != target:
                raise deny()
            fresh = await self.api.get_userinfo_by_id(target)
            if not erasure.regular_account(fresh) or fresh.is_deactivated:
                raise deny()
            row = await self.run(self.ledger.advance, row, fresh.creation_ts)
        fresh = await self.api.get_userinfo_by_id(target)
        if not erasure.regular_account(fresh) or fresh.is_deactivated or fresh.creation_ts != row.target_ts:
            raise deny()
        # Complete the *whole* Synapse handler, even on replay after its flag was set.
        # This path must never call finish() on the deletion flow or cancel a purchase.
        if not await erasure.deactivate_owner(old):
            raise deny()
        fresh = await self.api.get_userinfo_by_id(target)
        if not erasure.regular_account(fresh) or fresh.is_deactivated:
            raise deny()
        await self.run(self.ledger.advance, row, fresh.creation_ts)


class ReplacementResource(DirectServeJsonResource):
    def __init__(self, service, operation):
        super().__init__()
        self.service = service
        self.operation = operation

    async def _async_render_POST(self, request):
        required = {"request": {"email"}, "confirm": {"challenge_id", "code", "credential", "consent"},
                    "status": {"credential"}}
        body = require_fields(request, required[self.operation])
        admit(request, self.service.budget)
        try:
            return await getattr(self.service, self.operation)(request, body)
        except SynapseError:
            raise
        except Exception:
            raise SynapseError(503, "Profile replacement is temporarily unavailable.", Codes.UNKNOWN) from None
