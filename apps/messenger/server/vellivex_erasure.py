# SPDX-License-Identifier: GPL-3.0-or-later
"""Account-bound, deletion-only authorizations for the pinned Synapse deployment."""

import logging
import re
import shutil

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource
from synapse.types import create_requester

from vellivex_email_auth import admit, deliver_challenge, require_fields
from vellivex_email_state import AccountClosed, AddressBudget, CLOSURE_ACTIONS, ERASURE_ACTIONS, InvalidEmail, RateLimited, normalize_email

BASE = "/_synapse/client/vellivex/erasure/"
LOCALPART = re.compile(r"vx_[0-9a-f]{32}\Z")
logger = logging.getLogger(__name__)
UPLOAD_BATCH = 64


def deny():
    return SynapseError(403, "Account erasure authorization was not accepted.", Codes.FORBIDDEN)


class AccountErasure:
    def __init__(self, module, *, offline=False):
        self.module = module
        self.api = module.api
        self.state = module.state
        self.budget = AddressBudget(per_address=30, total=120)
        self.inflight = set()
        # Synapse 1.165.0 has no deactivate operation in ModuleApi. Use the same
        # lifecycle handler as account/deactivate, without any admin access token.
        self.lifecycle = self.api._hs.get_deactivate_account_handler()
        if offline:
            return
        for path in ("request", "confirm", "status", "execute"):
            self.api.register_web_resource(BASE + path, ErasureResource(self, path))
        self.api.looping_background_call(self.resume_pending, 60_000, desc="vellivex_finish_account_erasure")

    async def owner(self, request):
        requester = await self.api.get_user_by_req(request)
        user_id = requester.user.to_string()
        if (not requester.device_id or not requester.access_token_id or requester.app_service_id or requester.is_guest
                or requester.authenticated_entity != user_id or not self.api.is_mine(requester.user)
                or not LOCALPART.fullmatch(requester.user.localpart)):
            raise deny()
        info = await self.api.get_userinfo_by_id(user_id)
        if not self.regular_account(info) or info.is_deactivated:
            raise deny()
        profiles = getattr(self.state, "profiles", None)
        if profiles is not None and not await self.api.defer_to_thread(
                profiles.valid_login, requester.user.localpart, info.creation_ts):
            raise deny()
        return requester

    @staticmethod
    def regular_account(info):
        return info is not None and not (info.is_admin or info.is_guest or info.appservice_id or info.user_type)

    async def require_hardened_for_enrollment(self, requester):
        user = requester.user.to_string()
        info = await self.api.get_userinfo_by_id(user)
        if not self.regular_account(info) or info.is_deactivated:
            raise deny()
        try:
            status = await self.api.defer_to_thread(self.module.billing.act, user, "status", info.creation_ts)
        except Exception:
            raise SynapseError(503, "Could not verify Hardened access.", Codes.UNKNOWN) from None
        if status.get("state") != "active":
            raise deny()

    def upload_preview(self, localpart):
        return self.module.dev and localpart in self.module.ultra_erasure_accounts

    async def request(self, request, body):
        requester = await self.owner(request)
        action = body["action"]
        try:
            email = normalize_email(body["email"])
        except InvalidEmail:
            raise deny() from None
        if (action not in ERASURE_ACTIONS or self.state.localpart_for(email) != requester.user.localpart
                or (action == "close_with_uploads" and not self.upload_preview(requester.user.localpart))
                or (self.module.dev and not email.endswith("@example.test"))):
            raise deny()
        address = admit(request, self.module.requests)
        if action == "enroll":
            await self.require_hardened_for_enrollment(requester)
        try:
            challenge = await self.api.defer_to_thread(self.state.issue, email, address, action, requester.device_id)
        except RateLimited:
            raise SynapseError(429, "Try again later.", Codes.LIMIT_EXCEEDED) from None
        except AccountClosed:
            raise deny() from None
        return await deliver_challenge(self.module, email, challenge)

    async def confirm(self, request, body):
        requester = await self.owner(request)
        action = body["action"]
        if (action not in ERASURE_ACTIONS or ("credential" in body) != (action != "revoke")
                or (action == "close_with_uploads" and not self.upload_preview(requester.user.localpart))):
            raise deny()
        if action == "enroll":
            await self.require_hardened_for_enrollment(requester)
        result = await self.api.defer_to_thread(
            self.state.confirm_erasure, requester.user.localpart, requester.device_id, action,
            body["challenge_id"], body["code"], body.get("credential"),
        )
        if not result:
            raise deny()
        if action in CLOSURE_ACTIONS:
            # The account request is already durable. The periodic worker retries independently.
            await self.finish(requester.user.localpart)
        return 200, {"state": result}

    async def status(self, request, body):
        requester = await self.owner(request)
        if "credential" in body and self.state.credential_hash(body["credential"]) is None:
            raise deny()
        status = await self.api.defer_to_thread(self.state.erasure_status, requester.user.localpart, body.get("credential"))
        response = {"state": status}
        profiles = getattr(self.state, "profiles", None)
        if profiles is not None and "credential" not in body and status == "unarmed":
            if await self.api.defer_to_thread(profiles.eligible, requester.user.localpart):
                response["replace_profile_v1"] = True
        if self.upload_preview(requester.user.localpart):
            response["upload_erasure_preview"] = True
        return 200, response

    async def execute(self, request, body):
        run = self.api.defer_to_thread
        credential = body["credential"]
        row = await run(self.state.lookup_credential, credential)
        if not row:
            raise deny()
        localpart, status = row
        if status == "armed":
            info = await self.api.get_userinfo_by_id(self.api.get_qualified_user_id(localpart))
            if not self.regular_account(info) or info.is_deactivated:
                raise deny()
            status = await run(self.state.request_erasure, localpart, credential)
            if not status:
                raise deny()
        if status != "complete":
            await self.finish(localpart)
            status = await run(self.state.erasure_status, localpart, credential)
        return (200 if status == "complete" else 202), {"state": status}

    async def finish(self, localpart):
        if localpart in self.inflight:
            return
        self.inflight.add(localpart)
        try:
            run = self.api.defer_to_thread
            if not await run(self.state.begin_erasure_attempt, localpart):
                return
            user_id = self.api.get_qualified_user_id(localpart)
            info = await self.api.get_userinfo_by_id(user_id)
            if not self.regular_account(info):
                return
            uploads = await run(self.state.erases_uploads, localpart)
            if uploads:
                self.preview_media_repository()
            # The client never supplies the subject. It comes from the previously
            # consented record; no login token or administrator credential is retained.
            # Complete the whole handler on retries: the deactivated flag alone precedes
            # backup purge and room departure processing in Synapse.
            billing = getattr(self.module, "billing", None)
            if await self.deactivate_owner(user_id):
                if billing is not None:
                    await run(billing.close_account, user_id)
                if uploads and not await self.remove_owner_uploads(user_id):
                    return
                await run(self.state.finish_erasure, localpart)
        except Exception as error:
            # No credential, code, request body, email, or exception text in our logs.
            logger.warning("Account erasure remains pending (%s)", type(error).__name__)
        finally:
            self.inflight.discard(localpart)

    async def deactivate_owner(self, user_id):
        await self.lifecycle.deactivate_account(user_id, True, create_requester(user_id), by_admin=False)
        info = await self.api.get_userinfo_by_id(user_id)
        return self.regular_account(info) and info.is_deactivated

    def preview_media_repository(self):
        # The reviewed helper can verify primary local storage only. Additional
        # media backends need their own deletion and confirmation mechanisms.
        if not self.module.dev:
            raise RuntimeError("Upload erasure preview requires the development server")
        repo = self.api._hs.get_media_repository()
        if repo.media_storage.storage_providers or repo.media_storage.local_provider is None:
            raise RuntimeError("Unsupported media storage for upload erasure")
        return repo

    async def remove_owner_uploads(self, user_id):
        info = await self.api.get_userinfo_by_id(user_id)
        if not self.regular_account(info) or not info.is_deactivated:
            return False
        repo = self.preview_media_repository()
        media, _ = await repo.store.get_local_media_by_user_paginate(0, UPLOAD_BATCH, user_id)
        if not media:
            return True
        # Read the uploader from Synapse. Neither an account nor a media ID is
        # accepted from the client. Shared-room membership conveys no ownership.
        if any(item.user_id != user_id or item.url_cache for item in media):
            raise RuntimeError("Unexpected media ownership or storage")
        ids = [item.media_id for item in media]

        def remove_thumbnails():
            for media_id in ids:
                try:
                    shutil.rmtree(repo.filepaths.local_media_thumbnail_dir(media_id))
                except FileNotFoundError:
                    pass

        # Synapse ignores thumbnail removal errors. Preserve its ownership row
        # for retry if that directory cannot be cleared.
        await self.api.defer_to_thread(remove_thumbnails)
        deleted, _ = await repo.delete_local_media_ids(ids)
        if set(deleted) != set(ids):
            return False
        _, remaining = await repo.store.get_local_media_by_user_paginate(0, 1, user_id)
        return remaining == 0

    async def reconcile_restored(self):
        # This process has no listener or periodic jobs. Imported receipts must
        # complete their local work before a new homeserver can bind a port.
        run = self.api.defer_to_thread
        while batch := await run(self.state.restored_closures):
            for localpart in batch:
                await self.reconcile_restored_account(localpart)
                await run(self.state.finish_restored_closure, localpart)

    async def reconcile_restored_account(self, localpart):
        user_id = self.api.get_qualified_user_id(localpart)
        uploads = await self.api.defer_to_thread(self.state.erases_uploads, localpart)
        repo = self.preview_media_repository() if uploads else None
        info = await self.api.get_userinfo_by_id(user_id)
        if info is None:
            # A snapshot can predate this account. Retain its closure binding
            # and check the restored database for orphaned account records.
            tables = ["access_tokens", "refresh_tokens", "devices", "e2e_device_keys_json",
                      "e2e_room_keys_versions", "e2e_room_keys"]
            if uploads:
                tables.append("local_media_repository")
            pool = self.api._hs.get_datastores().main.db_pool
            for table in tables:
                value = await pool.simple_select_one_onecol(table, {"user_id": user_id}, "user_id", allow_none=True)
                if value is not None:
                    raise RuntimeError("Found restored data without its Messenger account")
            return
        if not self.regular_account(info) or not await self.deactivate_owner(user_id):
            raise RuntimeError("Could not confirm restored account closure")
        if repo is not None:
            _, remaining = await repo.store.get_local_media_by_user_paginate(0, 1, user_id)
            while remaining:
                await self.remove_owner_uploads(user_id)
                _, after = await repo.store.get_local_media_by_user_paginate(0, 1, user_id)
                if after >= remaining:
                    raise RuntimeError("Could not finish restored upload cleanup")
                remaining = after

    async def resume_pending(self):
        for localpart in await self.api.defer_to_thread(self.state.pending_erasures):
            await self.finish(localpart)
        if self.module.dev:
            for localpart in await self.api.defer_to_thread(self.state.completed_upload_checks):
                try:
                    await self.remove_owner_uploads(self.api.get_qualified_user_id(localpart))
                except Exception as error:
                    logger.warning("Upload erasure recheck remains pending (%s)", type(error).__name__)


class ErasureResource(DirectServeJsonResource):
    def __init__(self, flow, operation):
        super().__init__()
        self.flow = flow
        self.operation = operation

    async def _async_render_POST(self, request):
        required = {
            "request": {"email", "action"}, "confirm": {"action", "challenge_id", "code"},
            "status": set(), "execute": {"credential"},
        }
        optional = {"credential"} if self.operation in ("status", "confirm") else set()
        body = require_fields(request, required[self.operation], optional=optional)
        admit(request, self.flow.budget)
        return await getattr(self.flow, self.operation)(request, body)
