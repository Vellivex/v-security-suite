# SPDX-License-Identifier: GPL-3.0-or-later
"""Account-bound hosted checkout and offline access. All prices are verified server-side."""
import contextlib
import hashlib
import hmac
import re
import secrets
import sqlite3
import threading
import time

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource

from vellivex_email_auth import admit, private_text, require_fields
from vellivex_email_state import AddressBudget
from vellivex_hardened_pilot import GrandfatheredAccounts, PERIOD_MAX, SKU, ticket
from vellivex_stripe_api import Stripe, checked_url, check_price
import vellivex_stripe_events as events

BASE = "/_synapse/client/vellivex/hardened/"
RETURN_URL = "https://www.vellivex.com/messenger"
PROVIDER_ID = re.compile(r"[a-zA-Z0-9_]{5,180}\Z")


class HardenedBilling:
    def __init__(self, module, settings=None, provider=None, clock=time.time):
        self.module = module
        self.db = module.state.database.with_name("hardened.sqlite")
        self.key = self.provider = self.price = None
        self.events_secret = self.portal_configuration = None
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
            portal = settings.get("portal_configuration_id")
            secret_path = settings.get("stripe_webhook_secret_file")
            if portal is not None or secret_path is not None:
                if not isinstance(portal, str) or not re.fullmatch(r"bpc_[A-Za-z0-9_]{1,176}", portal) or not secret_path:
                    raise ValueError("Incomplete dedicated portal or events configuration")
                secret = private_text(secret_path)
                if not re.fullmatch(r"whsec_[A-Za-z0-9_=-]{16,255}", secret):
                    raise ValueError("Invalid webhook signing secret")
                self.portal_configuration = portal
                self.events_secret = secret.encode("ascii")
            self.key = key
            self.provider = provider or Stripe(private_text(settings["stripe_restricted_key_file"]))
            with self.connect() as db:
                db.execute("""CREATE TABLE IF NOT EXISTS purchases
                    (owner TEXT PRIMARY KEY, nonce TEXT NOT NULL, created INTEGER NOT NULL, session TEXT)""")
                events.initialize(db)
        self.cohort = GrandfatheredAccounts(self.db.parent, module.state.identity_secret)
        module.api.register_web_resource(events.ENDPOINT, events.StripeEventResource(self))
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

    def bound_subscription(self, subject, session):
        subscription = (session or {}).get("subscription")
        if subscription and (subscription.get("metadata", {}).get("vellivex_binding") != subject or
                             not session.get("customer") or session["customer"] != subscription.get("customer")):
            raise ValueError("Unexpected subscription owner")
        return subscription

    def matches_checkout_price(self, sid):
        items = self.provider.api("GET", "/v1/checkout/sessions/" + sid + "/line_items", {"limit": 2})
        lines = items["data"]
        return (items["has_more"] is False and len(lines) == 1 and lines[0].get("quantity") == 1
                and lines[0]["price"]["id"] == self.price)

    def recover_session(self, subject, row):
        # A network timeout may leave a real Checkout or subscription with only its attempt stored locally.
        nonce, created, _ = row
        filters = {"created[gte]": created - 60, "created[lte]": created + 24 * 3600, "limit": 25}
        found = None
        seen = set()
        while True:
            page = self.provider.api("GET", "/v1/checkout/sessions", filters)
            if not isinstance(page["data"], list) or type(page["has_more"]) is not bool:
                raise ValueError("Incomplete checkout recovery")
            for listed in page["data"]:
                if listed.get("client_reference_id") != subject or listed.get("mode") != "subscription":
                    continue
                attempt = (listed.get("metadata") or {}).get("vellivex_attempt")
                if attempt is not None and attempt != nonce:
                    continue
                session = self.session(subject, listed["id"])
                if not self.matches_checkout_price(session["id"]):
                    raise ValueError("Unexpected terms on unresolved account checkout")
                if found and found["id"] != session["id"]:
                    raise ValueError("Multiple possible checkouts need review")
                found = session
            if not page["has_more"]:
                break
            cursor = page["data"][-1]["id"] if page["data"] else None
            if not isinstance(cursor, str) or not events.SESSION_ID.fullmatch(cursor) or cursor in seen or len(seen) >= 100:
                raise ValueError("Incomplete checkout recovery")
            seen.add(cursor)
            filters["starting_after"] = cursor
        if found:
            self.save(subject, nonce, created, found["id"])
        return found

    def paid_until(self, subject, subscription, now):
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
        return expiry

    def act(self, user, operation, registered=None):
        profiles = getattr(self.module.state, "profiles", None)
        if profiles is None:
            return self._act(user, operation, registered, user)
        with profiles.lock:
            payer, original_ts = profiles.billing_owner(user, registered)
            return self._act(user, operation, original_ts, payer)

    def _act(self, user, operation, registered, payer, *, fresh=False):
        if self.cohort.exists():
            if self.module.state.erasure_status(user[1:].split(":", 1)[0]) in ("pending", "complete"):
                raise ValueError("Account closure is in progress")
            receipt = self.cohort.grant(payer, registered, int(self.clock()), profile=user)
            if receipt is not None:
                if operation == "checkout":
                    return {"state": "active", "entitlement": receipt, "complimentary": True}
                if operation == "status":
                    result = {"state": "active", "entitlement": receipt, "complimentary": True}
                    if self.provider is not None and self.portal_configuration:
                        subject = self.subject(payer)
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
        subject = self.subject(payer)
        with self.lock(subject):
            if self.module.state.erasure_status(user[1:].split(":", 1)[0]) in ("pending", "complete"):
                raise ValueError("Account closure is in progress")
            row = self.record(subject)
            now = int(self.clock())
            if not fresh and operation == "status" and row and row[2] and self.events_secret:
                status = events.cached_status(self, subject, row[2], now, user)
                if status is not None:
                    return status
            session = None
            if row:
                session = self.session(subject, row[2]) if row[2] else self.recover_session(subject, row)
            subscription = self.bound_subscription(subject, session)
            if subscription and operation == "portal":
                customer = session["customer"]
                if not isinstance(customer, str) or not PROVIDER_ID.fullmatch(customer):
                    raise ValueError("Missing purchase customer")
                if not self.portal_configuration:
                    return {"state": "unavailable"}
                portal = self.provider.api("POST", "/v1/billing_portal/sessions", {
                    "customer": customer, "return_url": RETURN_URL, "configuration": self.portal_configuration})
                return {"url": checked_url(portal["url"], "billing.stripe.com")}
            if subscription and subscription.get("status") not in ("canceled", "incomplete_expired"):
                expiry = self.paid_until(subject, subscription, now)
                if expiry:
                    return {"state": "active", "entitlement": ticket(self.key, user, min(expiry, now+PERIOD_MAX), now),
                            "can_manage": bool(self.portal_configuration)}
                return {"state": "pending", "can_manage": bool(self.portal_configuration)}
            if operation == "portal":
                return {"state": "unavailable"}
            if not self.portal_configuration or not self.events_secret:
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
            if row and not session and now - row[1] < 23 * 3600:
                nonce, created = row[:2]
            else:
                nonce, created = secrets.token_hex(24), now
                self.save(subject, nonce, created, None)
            session = self.provider.api("POST", "/v1/checkout/sessions", {
                "mode": "subscription", "line_items[0][price]": self.price, "line_items[0][quantity]": 1,
                "client_reference_id": subject, "subscription_data[metadata][vellivex_binding]": subject,
                "metadata[vellivex_attempt]": nonce,
                "success_url": RETURN_URL, "cancel_url": RETURN_URL,
            }, nonce=nonce)
            url = checked_url(session["url"], "checkout.stripe.com")
            if not PROVIDER_ID.fullmatch(session["id"]) or not session["id"].startswith("cs_"):
                raise ValueError("Invalid checkout reference")
            self.save(subject, nonce, created, session["id"])
            return {"url": url}

    def close_account(self, user):
        profiles = getattr(self.module.state, "profiles", None)
        if profiles is not None:
            with profiles.lock:
                payer, _ = profiles.billing_owner(user, None, closing_account=True)
                return self._close_account(payer)
        return self._close_account(user)

    def _close_account(self, user):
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
            if self.provider is None:
                raise RuntimeError("Subscription closure needs its configured provider")
            session = self.session(subject, row[2]) if row[2] else self.recover_session(subject, row)
            if not session and self.clock() - row[1] < 300:
                raise RuntimeError("Retry closure after the outstanding provider request settles")
            if session:
                sid = session["id"]
                if session["status"] == "open":
                    self.provider.api("POST", "/v1/checkout/sessions/" + sid + "/expire")
                    session = self.session(subject, sid)
                sub = self.bound_subscription(subject, session)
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
                if self.provider is not None:
                    db.execute("DELETE FROM stripe_entitlements WHERE owner=?", (subject,))
                    db.execute("DELETE FROM stripe_events WHERE owner=?", (subject,))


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
            if self.billing.cohort.exists() or getattr(module.state, "profiles", None) is not None:
                info = await module.api.get_userinfo_by_id(user)
                if info is None or info.is_deactivated or not module.erasure.regular_account(info):
                    raise ValueError("A current regular account is required")
                return 200, await module.api.defer_to_thread(self.billing.act, user, self.operation, info.creation_ts)
            return 200, await module.api.defer_to_thread(self.billing.act, user, self.operation)
        except Exception:
            raise SynapseError(503, "Billing is temporarily unavailable.", Codes.UNKNOWN) from None
