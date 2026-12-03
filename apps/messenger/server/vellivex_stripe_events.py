# SPDX-License-Identifier: GPL-3.0-or-later
"""Accept signed Stripe snapshot notifications and reconcile the latest purchased session."""
import hashlib
import hmac
import json
import re
from http import HTTPStatus

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import DirectServeJsonResource

ENDPOINT = "/_synapse/client/vellivex/hardened/stripe-events"
CHECKOUT = frozenset("checkout.session." + x for x in
                     ("completed", "async_payment_succeeded", "async_payment_failed", "expired"))
INVOICES = {"invoice.paid", "invoice.payment_failed"}
SUBSCRIPTIONS = {"customer.subscription.updated", "customer.subscription.deleted"}
EVENTS = CHECKOUT | INVOICES | SUBSCRIPTIONS
OWNER = re.compile(r"[0-9a-f]{64}\Z")
EVENT_ID = re.compile(r"evt_[A-Za-z0-9_]{1,176}\Z")
SUB_ID = re.compile(r"sub_[A-Za-z0-9_]{1,176}\Z")
SESSION_ID = re.compile(r"cs_[A-Za-z0-9_]{1,177}\Z")
MAX_BODY = 512 * 1024
FRESHNESS = 90


def signed_event(raw, header, secret, now):
    if not isinstance(header, str) or len(header) > 2048 or len(raw) > MAX_BODY:
        raise ValueError("Invalid signature")
    stamps, signatures = [], []
    for piece in header.split(","):
        kind, separator, value = piece.strip().partition("=")
        if not separator:
            raise ValueError("Malformed signature")
        if kind == "t":
            stamps.append(value)
        elif kind == "v1" and re.fullmatch(r"[0-9a-f]{64}", value):
            signatures.append(value)
    if len(stamps) != 1 or not re.fullmatch(r"[0-9]{1,12}", stamps[0]) or abs(now-int(stamps[0])) > 300:
        raise ValueError("Invalid signature timestamp")
    expected = hmac.new(secret, stamps[0].encode("ascii")+b"."+raw, hashlib.sha256).hexdigest()
    if not any(hmac.compare_digest(expected, item) for item in signatures):
        raise ValueError("Invalid signature")
    event = json.loads(raw)
    if (not isinstance(event, dict) or event.get("object") != "event" or
            not EVENT_ID.fullmatch(event.get("id") or "") or not isinstance(event.get("type"), str)
            or type(event.get("livemode")) is not bool):
        raise ValueError("Invalid snapshot event")
    return event


def initialize(db):
    db.execute("""CREATE TABLE IF NOT EXISTS stripe_entitlements (
        owner TEXT PRIMARY KEY, session TEXT NOT NULL, subscription TEXT, state TEXT NOT NULL,
        paid_until INTEGER, checked INTEGER NOT NULL)""")
    db.execute("CREATE UNIQUE INDEX IF NOT EXISTS stripe_entitlements_subscription ON stripe_entitlements(subscription)")
    db.execute("""CREATE TABLE IF NOT EXISTS stripe_events (
        event TEXT PRIMARY KEY, owner TEXT NOT NULL, received INTEGER NOT NULL)""")
    db.execute("CREATE INDEX IF NOT EXISTS stripe_events_received ON stripe_events(received)")


def reference(event):
    obj = event["data"]["object"]
    kind = event["type"]
    if kind in CHECKOUT:
        return obj.get("client_reference_id"), obj.get("id"), None
    if kind in SUBSCRIPTIONS:
        return (obj.get("metadata") or {}).get("vellivex_binding"), None, obj.get("id")
    details = (obj.get("parent") or {}).get("subscription_details") or obj.get("subscription_details") or {}
    return (details.get("metadata") or {}).get("vellivex_binding"), None, details.get("subscription") or obj.get("subscription")


def receive(billing, event):
    """Unaffiliated events are acknowledged without reading or persisting their customer details."""
    if event["livemode"] is not billing.provider.live:
        raise ValueError("Incorrect provider mode")
    if event["type"] not in EVENTS or event.get("account"):
        return
    owner, event_session, linked_subscription = reference(event)
    if event["type"] in CHECKOUT:
        if not isinstance(event_session, str) or not SESSION_ID.fullmatch(event_session):
            return
    elif not isinstance(linked_subscription, str) or not SUB_ID.fullmatch(linked_subscription):
        return
    if not isinstance(owner, str) or not OWNER.fullmatch(owner):
        if not linked_subscription:
            return
        with billing.connect() as db:
            row = db.execute("SELECT owner FROM stripe_entitlements WHERE subscription=?",
                             (linked_subscription,)).fetchone()
        if not row:
            return
        owner = row[0]
    with billing.lock(owner):
        with billing.connect() as db:
            if db.execute("SELECT 1 FROM stripe_events WHERE event=?", (event["id"],)).fetchone():
                return
        row = billing.record(owner)
        if row is None:
            return
        if event_session and row[2] and event_session != row[2]:
            return
        sid = row[2] or event_session
        if not sid:
            # A checkout callback or the next authenticated refresh will recover the session.
            return
        session = billing.session(owner, sid)
        if row[2] is None:
            if (session.get("metadata") or {}).get("vellivex_attempt") != row[0]:
                return
            if not billing.matches_checkout_price(sid):
                return
        sub = billing.bound_subscription(owner, session)
        if linked_subscription and (not sub or sub["id"] != linked_subscription):
            return
        now = int(billing.clock())
        paid_until = billing.paid_until(owner, sub, now) if sub else None
        if sub and sub.get("status") not in ("canceled", "incomplete_expired"):
            state = "active" if paid_until else "pending"
        elif session.get("status") == "open":
            state = "checkout_open"
        else:
            state = "available"
        with billing.connect() as db:
            changed = db.execute("UPDATE purchases SET session=? WHERE owner=? AND nonce=? AND (session=? OR session IS NULL)",
                                 (sid, owner, row[0], sid)).rowcount
            if changed != 1:
                return
            db.execute("""INSERT INTO stripe_entitlements VALUES(?,?,?,?,?,?) ON CONFLICT(owner)
                       DO UPDATE SET session=excluded.session, subscription=excluded.subscription, state=excluded.state,
                       paid_until=excluded.paid_until, checked=excluded.checked""",
                       (owner, sid, sub["id"] if sub else None, state, paid_until, now))
            db.execute("DELETE FROM stripe_events WHERE received<?", (now-31*86400,))
            db.execute("INSERT OR IGNORE INTO stripe_events VALUES(?,?,?)", (event["id"], owner, now))


def cached_status(billing, owner, sid, now, user):
    with billing.connect() as db:
        found = db.execute("""SELECT state,subscription,paid_until,checked FROM stripe_entitlements
                              WHERE owner=? AND session=?""", (owner,sid)).fetchone()
    if not found or not 0 <= now-found[3] < FRESHNESS:
        return None
    state, subscription, expiry, _ = found
    if state == "active":
        if not expiry or expiry <= now:
            return None
        from vellivex_hardened_pilot import PERIOD_MAX, ticket
        return {"state": "active", "can_manage": True,
                "entitlement": ticket(billing.key, user, min(expiry, now+PERIOD_MAX), now)}
    if state == "checkout_open":
        return {"state": "pending", "checkout_open": True}
    result = {"state": state}
    if subscription:
        result["can_manage"] = True
    return result


class StripeEventResource(DirectServeJsonResource):
    def __init__(self, billing):
        super().__init__()
        self.billing = billing

    async def _async_render_POST(self, request):
        request.setHeader(b"Cache-Control", b"no-store")
        if not self.billing.events_secret or self.billing.provider is None:
            raise SynapseError(HTTPStatus.SERVICE_UNAVAILABLE, "Billing events are disabled.", Codes.UNKNOWN)
        if request.args or (request.getHeader("Content-Type") or "").partition(";")[0].strip().lower() != "application/json":
            raise SynapseError(HTTPStatus.BAD_REQUEST, "Expected a JSON event.", Codes.INVALID_PARAM)
        raw = request.content.read(MAX_BODY+1)
        if len(raw) > MAX_BODY:
            raise SynapseError(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "Event is too large.", Codes.TOO_LARGE)
        try:
            event = signed_event(raw, request.getHeader("Stripe-Signature"), self.billing.events_secret,
                                 int(self.billing.clock()))
            if event["livemode"] is not self.billing.provider.live:
                raise ValueError("Incorrect provider mode")
        except (ValueError, TypeError, RecursionError):
            raise SynapseError(HTTPStatus.BAD_REQUEST, "Invalid signed billing event.", Codes.INVALID_PARAM) from None
        try:
            await self.billing.module.api.defer_to_thread(receive, self.billing, event)
        except Exception:
            raise SynapseError(HTTPStatus.SERVICE_UNAVAILABLE, "Billing event could not be reconciled.", Codes.UNKNOWN) from None
        return 200, {"received": True}
