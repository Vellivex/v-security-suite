# SPDX-License-Identifier: GPL-3.0-or-later
"""Authenticated exact-handle lookup. Names and capabilities never enter a URL."""

import json
import sqlite3
import time

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource
from synapse.types import UserID

from vellivex_contact_state import ContactChanged, ContactClosed, ContactLimit, NameUnavailable, valid_owner
from vellivex_email_auth import admit
from vellivex_email_state import AddressBudget, RateLimited

BASE = "/_synapse/client/vellivex/contacts/"
LIMITS = {"self": 30, "username": 5, "link": 5, "resolve": 10}
FIELDS = {"self": (set(),), "username": ({"username", "revision"},), "link": ({"action", "revision"},),
          "resolve": ({"username"}, {"token"})}


def invalid():
    return SynapseError(400, "Invalid contact request.", Codes.INVALID_PARAM)


def denied():
    return SynapseError(403, "Contact access denied.", Codes.FORBIDDEN)


def missing():
    return SynapseError(404, "Contact not available.", Codes.NOT_FOUND)


def unique(pairs):
    if len(dict(pairs)) != len(pairs):
        raise ValueError("Duplicate field")
    return dict(pairs)


def parse(request, operation):
    if request.args or (request.getHeader("Content-Type") or "").split(";")[0].strip().lower() != "application/json":
        raise invalid()
    data = request.content.read(1025)
    if len(data) > 1024:
        raise SynapseError(413, "Contact request too large.", Codes.TOO_LARGE)
    try:
        body = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
    except (ValueError, UnicodeError, RecursionError):
        raise invalid() from None
    if type(body) is not dict or set(body) not in FIELDS[operation]:
        raise invalid()
    return body


class ContactDirectory:
    def __init__(self, module, now=time.monotonic):
        self.module = module
        self.api = module.api
        self.book = module.state.contacts
        self.api.register_third_party_rules_callbacks(
            on_user_deactivation_status_changed=self.deactivation_changed)
        # A burst of lookups must not prevent a user from revoking a link.
        self.addresses = {}
        self.accounts = {}
        for operation, limit in LIMITS.items():
            self.addresses[operation] = AddressBudget(per_address=limit * 4, total=limit * 40, now=now)
            self.accounts[operation] = AddressBudget(per_address=limit, total=limit * 40, now=now)
            self.api.register_web_resource(BASE + operation, ContactResource(self, operation))

    async def deactivation_changed(self, user_id, deactivated, by_admin):
        user = UserID.from_string(user_id)
        if (deactivated and self.api.is_mine(user) and valid_owner(user.localpart)
                and self.api.get_qualified_user_id(user.localpart) == user_id):
            await self.api.defer_to_thread(self.book.deactivate, user.localpart)

    async def eligible_id(self, localpart):
        if not valid_owner(localpart):
            return None
        uid = self.api.get_qualified_user_id(localpart)
        info = await self.api.get_userinfo_by_id(uid)
        if (not self.module.erasure.regular_account(info) or info.is_deactivated or info.locked or info.suspended
                or not info.approved or info.is_shadow_banned or info.user_id.to_string() != uid
                or info.user_id.localpart != localpart or not self.api.is_mine(info.user_id)
                or await self.api._hs.get_account_validity_handler().is_user_expired(uid)):
            return None
        return uid

    async def execute(self, request, operation, body):
        requester = await self.api.get_user_by_req(request)
        owner = requester.user.localpart
        uid = requester.user.to_string()
        if (not requester.device_id or not requester.access_token_id or requester.is_guest
                or requester.app_service_id is not None or requester.authenticated_entity != uid
                or not self.api.is_mine(requester.user) or not valid_owner(owner)
                or self.api.get_qualified_user_id(owner) != uid):
            raise denied()
        self.accounts[operation].admit(owner)
        if await self.eligible_id(owner) != uid:
            raise denied()
        run = self.api.defer_to_thread
        if operation == "resolve":
            field, value = next(iter(body.items()))
            localpart = await run(self.book.resolve, owner, field, value)
            if not localpart:
                raise missing()
            target = await self.eligible_id(localpart)
            # Account checks can yield. If revocation, closure or a rename won the race,
            # never return an ID for the superseded handle.
            if not target or await run(self.book.resolve, owner, field, value) != localpart:
                raise missing()
            return {"user_id": target}
        if operation == "self":
            result = await run(self.book.read, owner)
        else:
            result = await run(self.book.change, owner, body["revision"], operation,
                               body["username" if operation == "username" else "action"])
        return {"user_id": uid, **result}


class ContactResource(DirectServeJsonResource):
    def __init__(self, directory, operation):
        super().__init__()
        self.directory = directory
        self.operation = operation

    async def _async_render_POST(self, request):
        request.setHeader(b"Cache-Control", b"no-store")
        admit(request, self.directory.addresses[self.operation])
        body = parse(request, self.operation)
        try:
            return 200, await self.directory.execute(request, self.operation, body)
        except (RateLimited, ContactLimit):
            raise SynapseError(429, "Try again later.", Codes.LIMIT_EXCEEDED) from None
        except ContactClosed:
            raise denied() from None
        except ContactChanged:
            raise SynapseError(409, "Refresh your contact settings.", "M_CONFLICT") from None
        except NameUnavailable:
            raise SynapseError(409, "Username unavailable.", Codes.USER_IN_USE) from None
        except ValueError:
            raise invalid() from None
        except sqlite3.Error:
            raise SynapseError(503, "Contact service unavailable.", Codes.UNKNOWN) from None
