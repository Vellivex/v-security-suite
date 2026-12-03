# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic Stripe snapshot delivery, commercial lifecycle and retry behavior."""
from io import BytesIO
import asyncio
import hashlib
import hmac
import json
import unittest
from unittest.mock import patch

from synapse.api.errors import SynapseError
import test_hardened as fixture
import vellivex_stripe_events as events
from vellivex_hardened import HardenedBilling


class Request:
    args = {}

    def __init__(self, raw, header):
        self.content = BytesIO(raw)
        self.headers = {"Content-Type": "application/json", "Stripe-Signature": header}

    def getHeader(self, key):
        return self.headers.get(key)

    def setHeader(self, key, value):
        pass


class WebhookIntegration(unittest.TestCase):
    def setUp(self):
        self.base = fixture.HardenedTests()
        self.base.setUp()
        self.addCleanup(self.base.doCleanups)
        self.flow = self.base.flow
        self.owner = self.base.owner
        self.subject = self.flow.subject(self.owner)
        self.now = self.base.now

        async def run(fn, *args):
            return fn(*args)

        self.flow.module.api.defer_to_thread = run
        self.resource = events.StripeEventResource(self.flow)

    def sign(self, raw, timestamp=None):
        stamp = str(self.now if timestamp is None else timestamp)
        digest = hmac.new(self.flow.events_secret, stamp.encode()+b"."+raw, hashlib.sha256).hexdigest()
        return f"t={stamp},v1={digest}"

    def deliver(self, kind, obj, event_id, live=False):
        body = json.dumps({"object":"event", "type":kind, "id":event_id, "livemode":live, "data":{"object":obj}}).encode()
        return asyncio.run(self.resource._async_render_POST(Request(body, self.sign(body))))

    def count(self, table):
        with self.flow.connect() as db:
            return db.execute("SELECT count(*) FROM " + table).fetchone()[0]

    def test_raw_signature_rotation_tolerance_and_disabled_service(self):
        raw = b'{"object":"event","id":"evt_rotation","type":"invoice.paid","livemode":false}'
        valid = self.sign(raw)
        self.assertEqual(events.signed_event(raw, valid+",v1="+"0"*64, self.flow.events_secret,self.now)["id"], "evt_rotation")
        for data, header in ((raw+b" ",valid), (raw,None), (raw,valid+",t=123"), (raw,self.sign(raw,self.now-301)),
                             (raw,self.sign(raw,self.now+301)), (raw,"t=1,v1=bogus")):
            with self.assertRaises(SynapseError) as caught:
                asyncio.run(self.resource._async_render_POST(Request(data,header)))
            self.assertEqual(caught.exception.code, 400)
        with self.assertRaises(SynapseError) as caught:
            self.deliver("invoice.paid", {}, "evt_mode", True)
        self.assertEqual(caught.exception.code, 400)
        disabled=events.StripeEventResource(HardenedBilling(self.flow.module))
        with self.assertRaises(SynapseError) as caught:
            asyncio.run(disabled._async_render_POST(Request(raw,valid)))
        self.assertEqual(caught.exception.code, 503)

    def test_paid_renewal_failure_cancellation_replay_out_of_order_and_closure(self):
        session, sub = self.base.subscribe()
        self.assertEqual(self.deliver("checkout.session.completed", session, "evt_start")[0], 200)
        with patch.object(self.base.provider, "api", side_effect=AssertionError("Unexpected lookup")):
            self.deliver("checkout.session.completed", session, "evt_start")
            self.assertEqual(self.flow.act(self.owner, "status")["state"], "active")
        sub["items"]["data"][0]["current_period_end"] += 1800
        invoice = {"parent":{"subscription_details":{"subscription":sub["id"], "metadata":{"vellivex_binding":self.subject}}}}
        self.deliver("invoice.paid",invoice,"evt_renew")
        with self.flow.connect() as db:
            self.assertEqual(db.execute("SELECT paid_until FROM stripe_entitlements").fetchone()[0], self.now+3600)
        sub["status"] = "past_due"
        self.deliver("invoice.payment_failed", {"subscription":sub["id"]}, "evt_past")
        self.assertEqual(self.flow.act(self.owner,"status")["state"], "pending")
        self.deliver("invoice.paid",invoice,"evt_out_of_order")
        self.assertEqual(self.flow.act(self.owner,"status")["state"], "pending")
        sub["status"] = "canceled"
        self.deliver("customer.subscription.deleted",sub,"evt_end")
        self.assertEqual(self.flow.act(self.owner,"status")["state"], "available")
        self.assertEqual(self.flow.act(self.base.other,"status")["state"], "available")
        self.flow.close_account(self.owner)
        self.assertEqual(self.count("stripe_entitlements"), 0)
        self.assertEqual(self.count("stripe_events"), 0)
        self.deliver("invoice.paid",invoice,"evt_post_closure")
        self.assertEqual(self.count("purchases"), 0)

    def test_failed_provider_verification_retries_and_foreign_events_are_ignored(self):
        session, sub = self.base.subscribe()
        with patch.object(self.base.provider, "api", side_effect=TimeoutError):
            with self.assertRaises(SynapseError) as caught:
                self.deliver("customer.subscription.updated",sub,"evt_retry")
            self.assertEqual(caught.exception.code, 503)
            self.deliver("invoice.paid",{"subscription":"sub_unrelated"},"evt_unrelated")
        self.assertEqual(self.count("stripe_events"), 0)
        self.deliver("customer.subscription.updated",sub,"evt_retry")
        self.deliver("checkout.session.completed",{**session,"id":"cs_wrong"},"evt_wrong_session")
        self.deliver("customer.subscription.updated",{**sub,"id":"sub_wrong"},"evt_wrong_sub")
        self.assertEqual(self.count("stripe_events"), 1)

    def test_async_event_recovers_only_the_matching_uncertain_checkout(self):
        self.base.provider.fail_once = True
        with self.assertRaises(TimeoutError):
            self.flow.act(self.owner,"checkout")
        entry = next(iter(self.base.provider.sessions.values()))
        nonce = entry["metadata"]["vellivex_attempt"]
        entry["metadata"]["vellivex_attempt"] = "different-attempt"
        self.deliver("checkout.session.async_payment_failed",entry,"evt_other_nonce")
        self.assertIsNone(self.flow.record(self.subject)[2])
        entry["metadata"]["vellivex_attempt"] = nonce
        self.deliver("checkout.session.async_payment_succeeded",entry,"evt_match_nonce")
        self.assertEqual(self.flow.record(self.subject)[2], entry["id"])
        self.assertEqual(self.flow.act(self.owner,"status"), {"state":"pending","checkout_open":True})

    def test_retry_and_closure_recover_unacknowledged_session_after_idempotency_window(self):
        self.base.provider.fail_once = True
        with self.assertRaises(TimeoutError):
            self.flow.act(self.owner, "checkout")
        self.base.now += 25 * 3600
        opened = self.flow.act(self.owner, "checkout")
        self.assertIn("checkout.stripe.com", opened["url"])
        self.assertEqual(len(self.base.provider.sessions), 1)
        row = self.flow.record(self.subject)
        self.flow.save(self.subject, row[0], row[1], None)
        with patch.object(self.base.provider, "api", side_effect=TimeoutError):
            with self.assertRaises(TimeoutError):
                self.flow.close_account(self.owner)
        self.assertIsNotNone(self.flow.record(self.subject))
        self.flow.close_account(self.owner)
        self.assertIsNone(self.flow.record(self.subject))
        self.assertEqual(self.base.provider.sessions[row[2]]["status"], "expired")

    def test_expiration_and_async_payment_use_latest_subscription_verification(self):
        session, sub = self.base.subscribe()
        sub["status"] = "incomplete"
        self.deliver("checkout.session.async_payment_failed", session, "evt_async_pending")
        self.assertEqual(self.flow.act(self.owner, "status")["state"], "pending")
        sub["status"] = "active"
        self.deliver("checkout.session.async_payment_succeeded", session, "evt_async_paid")
        self.assertEqual(self.flow.act(self.owner, "status")["state"], "active")
        self.flow.act(self.base.other, "checkout")
        another = list(self.base.provider.sessions.values())[1]
        another["status"] = "expired"
        self.deliver("checkout.session.expired", another, "evt_expired")
        self.assertEqual(self.flow.act(self.base.other, "status"), {"state": "available"})

    def test_no_new_commercial_session_on_legacy_configuration(self):
        self.flow.events_secret = self.flow.portal_configuration = None
        self.assertEqual(self.flow.act(self.owner,"checkout"), {"state":"unavailable"})
        self.assertEqual(self.base.provider.sessions, {})
