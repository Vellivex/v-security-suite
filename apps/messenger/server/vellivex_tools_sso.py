# SPDX-License-Identifier: GPL-3.0-or-later
"""Short-lived proof of a device-authorized, verified account for the Vellivex tools broker."""
import json
import re

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource

from vellivex_email_auth import admit, require_fields
from vellivex_email_state import AddressBudget, InvalidEmail, normalize_email
from vellivex_hardened import BASE
from vellivex_hardened_pilot import encode, signing_key

TOKEN = re.compile(r"[A-Za-z0-9_-]{43}\Z")
DESTINATIONS = {
    ("https://www.vellivex.com", path) for path in ("/apps/cipher/relay", "/apps/mail", "/apps/sms")
} | {("https://call.vellivex.com", "/call.html")} | {
    ("https://" + host + ".vellivex.com", "/") for host in ("vphone", "vdecoy", "vkey", "private")
}
BROKER = "https://call.vellivex.com"


def denied():
    return SynapseError(403, "Tools sign-in could not be verified. Use the tools email code.", Codes.FORBIDDEN)


def issue_tools_proof(billing, user, localpart, registered, body):
    try:
        email = normalize_email(body["email"])
    except (InvalidEmail, TypeError, ValueError):
        raise denied() from None
    if (any(not isinstance(body[k], str) for k in ("flow", "browser", "audience", "path")) or
            not TOKEN.fullmatch(body["flow"]) or not TOKEN.fullmatch(body["browser"]) or
            (body["audience"], body["path"]) not in DESTINATIONS or
            billing.module.state.localpart_for(email) != localpart or
            billing.module.state.erasure_status(localpart) in ("pending", "complete")):
        raise denied()
    status = billing.act(user, "status", registered)
    if status.get("state") != "active":
        raise denied()
    issuer = signing_key(billing.cohort.data) if status.get("complimentary") else billing.key
    if issuer is None:
        raise denied()
    now = int(billing.clock())
    claims = {"aud": BROKER, "iat": now, "exp": now + 60, "email": email, "sub": user,
              **{field: body[field] for field in ("flow", "browser", "audience", "path")}}
    message = "VXTOOLS1." + encode(json.dumps(claims, separators=(",", ":")).encode("ascii"))
    der = issuer.sign(message.encode("ascii"), ec.ECDSA(hashes.SHA256()))
    r, s = decode_dss_signature(der)
    return {"proof": message + "." + encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))}


class MessengerToolsAccessResource(DirectServeJsonResource):
    def __init__(self, module):
        super().__init__()
        self.module = module
        self.limit = AddressBudget(per_address=12, total=120)
        module.api.register_web_resource(BASE + "web-access", self)

    async def _async_render_POST(self, request):
        body = require_fields(request, {"email", "flow", "browser", "audience", "path"})
        admit(request, self.limit)
        owner = await self.module.erasure.owner(request)
        try:
            user = owner.user.to_string()
            info = await self.module.api.get_userinfo_by_id(user)
            if not self.module.erasure.regular_account(info) or info.is_deactivated:
                raise denied()
            return 200, await self.module.api.defer_to_thread(
                issue_tools_proof, self.module.billing, user, owner.user.localpart, info.creation_ts, body)
        except SynapseError:
            raise
        except Exception:
            raise SynapseError(503, "Tools sign-in is unavailable. Use the tools email code.", Codes.UNKNOWN) from None
