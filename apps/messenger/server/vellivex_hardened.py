# SPDX-License-Identifier: GPL-3.0-or-later
"""Account-bound hosted checkout and offline access. All prices are verified server-side."""
import contextlib
import hashlib
import hmac
import json
import re
import secrets
import sqlite3
import threading
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource

from vellivex_email_auth import admit, private_text, require_fields
from vellivex_email_state import AddressBudget
from vellivex_hardened_pilot import GrandfatheredAccounts, PERIOD_MAX, SKU, ticket

BASE = "/_synapse/client/vellivex/hardened/"
RETURN_URL = "https://www.vellivex.com/messenger"
STRIPE_VERSION = "2025-03-31.basil"
PROVIDER_ID = re.compile(r"[a-zA-Z0-9_]{5,180}\Z")


def checked_url(value, host):
    url = urlsplit(value)
    if url.scheme != "https" or url.netloc != host or not url.path.startswith("/"):
        raise ValueError("Unexpected provider URL")
    return value


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def check_price(price, expected_id, live):
    recurring = price.get("recurring") or {}
    if not (price["id"] == expected_id and price["currency"] == "gbp" and price["unit_amount"] == 499
            and recurring.get("interval") == "month" and recurring.get("interval_count") == 1
            and price.get("livemode") is live):
        raise ValueError("Hardened price must be GBP 4.99 per month in the configured account")


class Stripe:
    def __init__(self, key):
        if not key.startswith(("rk_test_", "rk_live_")):
            raise ValueError("Supply a restricted Stripe key")
        self.key = key
        self.live = key.startswith("rk_live_")
        self.http = build_opener(NoRedirect())

    def api(self, method, path, fields=None, nonce=None):
        if not path.startswith("/v1/") or "://" in path:
            raise ValueError("Invalid provider resource")
        data = urlencode(fields or {}).encode("ascii")
        url = "https://api.stripe.com" + path
        if method == "GET" and data:
            url += "?" + data.decode("ascii")
        headers = {"Authorization": "Bearer " + self.key, "Stripe-Version": STRIPE_VERSION}
        if nonce is not None:
            headers["Idempotency-Key"] = nonce
        req = Request(url, data=data if method == "POST" else None, headers=headers, method=method)
        try:
            with self.http.open(req, timeout=10) as response:
                data = response.read(512 * 1024 + 1)
        except HTTPError:
            # Provider bodies may contain account, checkout or payment information.
            raise RuntimeError("Billing provider rejected the request") from None
        if len(data) > 512 * 1024:
            raise ValueError("Unexpectedly large provider response")
        return json.loads(data)


class HardenedBilling:
    def __init__(self, module, settings=None, provider=None, clock=time.time):
        self.module = module
        self.db = module.state.database.with_name("hardened.sqlite")
        self.key = self.provider = self.price = None
        self.clock = clock
        self.locks = [threading.Lock() for _ in range(32)]
        self.limit = AddressBudget(per_address=20, total=120)
        if settings:
            key = serialization.load_pem_private_key(private_text(settings["issuer_key_file"]).encode(), None)
            if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
                raise ValueError("Hardened requires a P-256 issuer")
            self.price = settings["price_id"]
            if not PROVIDER_ID.fullmatch(self.price) or not self.price.startswith("price_"):
                raise ValueError("Invalid Hardened price ID")
            self.key = key
            self.provider = provider or Stripe(private_text(settings["stripe_restricted_key_file"]))
            with self.connect() as db:
                db.execute("""CREATE TABLE IF NOT EXISTS purchases
                    (owner TEXT PRIMARY KEY, nonce TEXT NOT NULL, created INTEGER NOT NULL, session TEXT)""")
        self.cohort = GrandfatheredAccounts(self.db.parent, module.state.identity_secret)
        for name in ("checkout", "status", "portal"):
            module.api.register_web_resource(BASE + name, BillingResource(self, name))

    @contextlib.contextmanager
    def connect(self):
        with contextlib.closing(sqlite3.connect(self.db, timeout=10)) as db, db:
            yield db

    def subject(self, user):
        return hmac.new(self.module.state.identity_secret, b"billing-v1\0" + user.encode(), hashlib.sha256).hexdigest()

    def lock(self, subject):
        return self.locks[int(subject[:2], 16) % len(self.locks)]

    def record(self, subject):
        with self.connect() as db:
            return db.execute("SELECT nonce, created, session FROM purchases WHERE owner=?", (subject,)).fetchone()

    def save(self, subject, nonce, created, session):
        with self.connect() as db:
            db.execute("INSERT OR REPLACE INTO purchases VALUES(?,?,?,?)", (subject, nonce, created, session))

    def check_price(self, price):
        check_price(price, self.price, self.provider.live)

    def session(self, subject, session_id):
        if not PROVIDER_ID.fullmatch(session_id) or not session_id.startswith("cs_"):
            raise ValueError("Invalid checkout reference")
        session = self.provider.api("GET", "/v1/checkout/sessions/" + session_id,
                                    {"expand[0]": "subscription.latest_invoice"})
        if (session["id"] != session_id or session["mode"] != "subscription" or
                session["client_reference_id"] != subject or session["livemode"] is not self.provider.live):
            raise ValueError("Unexpected checkout owner")
        return session

    def grant(self, user, subject, subscription, now):
        invoice = subscription.get("latest_invoice") or {}
        if (subscription.get("metadata", {}).get("vellivex_binding") != subject or
                subscription.get("status") != "active" or invoice.get("status") != "paid" or
                invoice.get("currency") != "gbp" or (invoice.get("amount_paid") or 0) <= 0):
            return None
        items = subscription["items"]["data"]
        if len(items) != 1 or items[0].get("quantity") != 1:
            return None
        self.check_price(items[0]["price"])
        expiry = items[0]["current_period_end"]
        if type(expiry) is not int or expiry <= now:
            return None
        return ticket(self.key, user, min(expiry, now + PERIOD_MAX), now)

    def act(self, user, operation, registered=None):
        if self.cohort.exists():
            if self.module.state.erasure_status(user[1:].split(":", 1)[0]) in ("pending", "complete"):
                raise ValueError("Account closure is in progress")
            receipt = self.cohort.grant(user, registered, int(self.clock()))
            if receipt is not None:
                if operation == "checkout":
                    return {"state": "active", "entitlement": receipt, "complimentary": True}
                if operation == "status":
                    result = {"state": "active", "entitlement": receipt, "complimentary": True}
                    if self.provider is not None:
                        subject = self.subject(user)
                        row = self.record(subject)
                        if row and row[2]:
                            try:
                                session = self.session(subject, row[2])
                                subscription = session.get("subscription") or {}
                                if (session.get("customer") and session["customer"] == subscription.get("customer")
                                        and subscription.get("metadata", {}).get("vellivex_binding") == subject):
                                    result["can_manage"] = True
                            except (OSError, RuntimeError, KeyError, ValueError):
                                pass  # Complimentary access continues when provider status cannot be verified.
                    return result
                # Existing paid customers retain their separately verified portal route.
        if self.provider is None:
            return {"state": "unavailable"}
        if operation in ("checkout", "portal") and self.db.with_name("hardened-restore-review").exists():
            raise RuntimeError("Reconcile restored billing references before modifying external billing")
        subject = self.subject(user)
        with self.lock(subject):
            if self.module.state.erasure_status(user[1:].split(":", 1)[0]) in ("pending", "complete"):
                raise ValueError("Account closure is in progress")
            row = self.record(subject)
            now = int(self.clock())
            session = self.session(subject, row[2]) if row and row[2] else None
            subscription = (session or {}).get("subscription")
            if subscription and (subscription.get("metadata", {}).get("vellivex_binding") != subject or
                                 not session.get("customer") or session["customer"] != subscription.get("customer")):
                raise ValueError("Unexpected subscription owner")
            if subscription and operation == "portal":
                customer = session["customer"]
                if not isinstance(customer, str) or not PROVIDER_ID.fullmatch(customer):
                    raise ValueError("Missing purchase customer")
                portal = self.provider.api("POST", "/v1/billing_portal/sessions",
                                           {"customer": customer, "return_url": RETURN_URL})
                return {"url": checked_url(portal["url"], "billing.stripe.com")}
            if subscription and subscription.get("status") not in ("canceled", "incomplete_expired"):
                receipt = self.grant(user, subject, subscription, now)
                return ({"state": "active", "entitlement": receipt, "can_manage": True} if receipt
                        else {"state": "pending", "can_manage": True})
            if operation == "portal":
                return {"state": "unavailable"}
            if session and session["status"] == "open":
                if operation == "checkout":
                    return {"url": checked_url(session["url"], "checkout.stripe.com")}
                return {"state": "pending", "checkout_open": True}
            if operation == "status":
                return {"state": "available", "can_manage": True} if subscription else {"state": "available"}
            price = self.provider.api("GET", "/v1/prices/" + self.price)
            self.check_price(price)
            if price.get("active") is not True:
                raise ValueError("Hardened price is inactive")
            if row and not row[2] and now - row[1] < 23 * 3600:
                nonce, created = row[:2]
            else:
                nonce, created = secrets.token_hex(24), now
                self.save(subject, nonce, created, None)
            session = self.provider.api("POST", "/v1/checkout/sessions", {
                "mode": "subscription", "line_items[0][price]": self.price, "line_items[0][quantity]": 1,
                "client_reference_id": subject, "subscription_data[metadata][vellivex_binding]": subject,
                "success_url": RETURN_URL, "cancel_url": RETURN_URL,
            }, nonce=nonce)
            url = checked_url(session["url"], "checkout.stripe.com")
            if not PROVIDER_ID.fullmatch(session["id"]) or not session["id"].startswith("cs_"):
                raise ValueError("Invalid checkout reference")
            self.save(subject, nonce, created, session["id"])
            return {"url": url}

    def close_account(self, user):
        self.cohort.remove(user)
        if self.db.with_name("hardened-restore-review").exists():
            raise RuntimeError("External billing references must be reconciled after restore")
        if not self.db.exists():
            return
        subject = self.subject(user)
        with self.lock(subject):
            row = self.record(subject)
            if not row:
                return
            if row[2]:
                if self.provider is None:
                    raise RuntimeError("Subscription closure needs its configured provider")
                session = self.session(subject, row[2])
                if session["status"] == "open":
                    self.provider.api("POST", "/v1/checkout/sessions/" + row[2] + "/expire")
                    session = self.session(subject, row[2])
                sub = session.get("subscription")
                if sub and sub["status"] not in ("canceled", "incomplete_expired"):
                    if (sub["metadata"].get("vellivex_binding") != subject or
                            not PROVIDER_ID.fullmatch(sub["id"]) or not sub["id"].startswith("sub_")):
                        raise ValueError("Invalid billing owner")
                    result = self.provider.api("DELETE", "/v1/subscriptions/" + sub["id"])
                    if result.get("status") != "canceled":
                        raise ValueError("Subscription closure unconfirmed")
                if session["status"] == "open":
                    raise ValueError("Checkout closure unconfirmed")
            with self.connect() as db:
                db.execute("DELETE FROM purchases WHERE owner=?", (subject,))


class BillingResource(DirectServeJsonResource):
    def __init__(self, billing, operation):
        super().__init__()
        self.billing, self.operation = billing, operation

    async def _async_render_POST(self, request):
        require_fields(request, set())
        module = self.billing.module
        owner = await module.erasure.owner(request)
        admit(request, self.billing.limit)
        try:
            user = owner.user.to_string()
            if self.billing.cohort.exists():
                info = await module.api.get_userinfo_by_id(user)
                if info is None or info.is_deactivated or not module.erasure.regular_account(info):
                    raise ValueError("A current regular account is required")
                return 200, await module.api.defer_to_thread(self.billing.act, user, self.operation, info.creation_ts)
            return 200, await module.api.defer_to_thread(self.billing.act, user, self.operation)
        except Exception:
            raise SynapseError(503, "Billing is temporarily unavailable.", Codes.UNKNOWN) from None
