# SPDX-License-Identifier: GPL-3.0-or-later
import base64
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import hardened_pilot as operator
from hardened_billing import issuer, private_pem
from manage import PILOT_DATABASES, atomic_write, write_config
from test_hardened import FixtureProvider, dedicated_settings
from vellivex_hardened import HardenedBilling
from vellivex_hardened_pilot import FREE_PERIOD, LEDGER, SKU, binding, signing_key

DOMAIN = "example.test"
A, B, C = ["@vx_" + d * 32 + ":" + DOMAIN for d in "123"]
SECRET = bytes(range(32))


def claims(receipt, key):
    ver, data, sig = receipt.split(".")
    unpack = lambda v: base64.urlsafe_b64decode(v + "=" * (-len(v) % 4))
    key.public_key().verify(unpack(sig), (ver + "." + data).encode("ascii"), ec.ECDSA(hashes.SHA256()))
    return unpack(data).decode().splitlines()


class GrandfatherTests(TestCase):
    def setUp(self):
        self.state = Path(self.enterContext(TemporaryDirectory()))
        self.data = self.state / "synapse"
        self.data.mkdir(mode=0o700)
        write_config(self.data / "homeserver.yaml", {"modules": [{"module":"vellivex_email_auth.EmailCodeModule","config":{}}]})
        atomic_write(self.data / "identity-secret", SECRET.hex())
        self.pin = self.state / "release.pub"
        issuer(self.data, self.pin)
        self.key = signing_key(self.data)
        with closing(sqlite3.connect(self.data / "email.sqlite")) as db, db:
            db.execute("CREATE TABLE erasure_authorizations(localpart TEXT,state TEXT)")
        self.module = SimpleNamespace(state=SimpleNamespace(database=self.data / "email.sqlite", identity_secret=SECRET,
                                      erasure_status=Mock(return_value="unarmed")), api=Mock())
        self.now = 1_000_000
        self.flow = HardenedBilling(self.module, clock=lambda:self.now)
        self.stack = Mock(state=self.state, meta={"domain":DOMAIN})
        self.active = {(A,100), (B,200)}
        self.frozen = self.state / "snapshot.json"
        self.make_snapshot([(A,100), (B,200)])
        self.enterContext(patch.object(operator, "active_pairs", side_effect=lambda stack, pairs:set(pairs) & self.active))

    def make_snapshot(self, entries):
        atomic_write(self.frozen, json.dumps({"accounts":[{"user_id":u,"creation_ts":ts} for u,ts in entries]}))
        self.digest = hashlib.sha256(self.frozen.read_bytes()).hexdigest()

    def change(self, action="grant-current", subset=False):
        return operator.membership(self.stack, self.frozen, self.digest, 2, self.pin, action, subset)

    def test_current_snapshot_only_persists_exact_signed_memberships_and_renews(self):
        self.assertEqual(self.change("check-current"), 2)
        self.assertFalse((self.data / LEDGER).exists())
        self.active.add((C,300))
        self.assertEqual(self.change(), 2)
        self.assertEqual(self.change(), 2)
        self.assertEqual((self.data / LEDGER).stat().st_mode & 0o777, 0o600)
        result = self.flow.act(A,"status",100)
        self.assertEqual(set(result), {"state","entitlement","complimentary"})
        self.assertIs(result["complimentary"], True)
        payload = claims(result["entitlement"], self.key)
        self.assertEqual(payload, [SKU,A,str(self.now),str(self.now + FREE_PERIOD)])
        self.assertEqual(self.flow.act(C,"status",300), {"state":"unavailable"})
        self.assertEqual(self.flow.act(A,"status",101), {"state":"unavailable"})
        self.assertEqual(self.flow.act(B,"portal",200), {"state":"unavailable"})
        self.now += FREE_PERIOD + 1
        fresh = HardenedBilling(self.module, clock=lambda:self.now).act(A,"status",100)
        self.assertEqual(int(claims(fresh["entitlement"], self.key)[3]), self.now + FREE_PERIOD)
        self.assertNotEqual(fresh["entitlement"], result["entitlement"])
        self.assertFalse((self.data / "hardened.sqlite").exists())
        with closing(self.flow.cohort.connect("ro")) as db:
            self.assertEqual({r[0] for r in db.execute("SELECT owner FROM members")}, {binding(SECRET,a) for a in (A,B)})

    def test_snapshot_mismatch_count_duplicates_and_replacement_denied(self):
        self.assertEqual(self.change(),2)
        original = self.digest
        self.make_snapshot([(A,100),(C,300)])
        with self.assertRaises(ValueError):
            self.change()
        with self.assertRaises(ValueError):
            operator.membership(self.stack,self.frozen,original,2,self.pin,"grant-current")
        self.make_snapshot([(A,100),(A,100)])
        with self.assertRaises(ValueError):
            self.change()
        self.make_snapshot([(A,100)])
        with self.assertRaises(ValueError):
            self.change()

    def test_paid_service_stays_free_and_existing_subscription_alone_has_portal(self):
        self.change()
        provider = FixtureProvider()
        flow = HardenedBilling(self.module, {"issuer_key_file":str(self.data/"hardened-issuer.pem"),
                              "price_id":"price_fixture", **dedicated_settings(self.data)}, provider, lambda:self.now)
        self.assertEqual(flow.act(A,"checkout",100)["state"], "active")
        self.assertEqual(flow.act(A,"portal",100), {"state":"unavailable"})
        self.assertEqual(provider.sessions,{})
        self.assertEqual(flow.act(C,"status",300), {"state":"available"})
        # A separately established historical paid subscription can still be managed.
        owner = flow.subject(A)
        flow.save(owner,"old",100,"cs_fixture_old")
        provider.sessions["cs_fixture_old"] = {"id":"cs_fixture_old","mode":"subscription","status":"complete",
            "livemode":False,"client_reference_id":owner,"customer":"cus_fixture","subscription":{
            "id":"sub_fixture","customer":"cus_fixture","status":"active","metadata":{"vellivex_binding":owner}}}
        self.assertTrue(flow.act(A,"status",100)["can_manage"])
        self.assertIn("billing.stripe.com",flow.act(A,"portal",100)["url"])
        self.assertEqual(len(provider.sessions),1)
        with patch.object(provider,"api",side_effect=TimeoutError):
            self.assertNotIn("can_manage",flow.act(A,"status",100))

    def test_closure_removes_membership_before_external_cleanup_and_rerun_never_restores_it(self):
        self.change()
        self.module.state.erasure_status.return_value = "pending"
        with self.assertRaises(ValueError):
            self.flow.act(A,"status",100)
        (self.data / "hardened-restore-review").touch()
        with self.assertRaises(RuntimeError):
            self.flow.close_account(A)
        self.module.state.erasure_status.return_value = "unarmed"
        self.assertEqual(self.change(),1)
        self.assertEqual(self.flow.act(A,"status",100), {"state":"unavailable"})

    def test_proofs_and_release_key_rotation_fail_closed(self):
        self.change()
        keyfile = self.data / "hardened-issuer.pem"
        atomic_write(keyfile,private_pem(ec.generate_private_key(ec.SECP256R1())))
        with self.assertRaises(ValueError):
            self.flow.act(A,"checkout",100)
        with self.assertRaises(ValueError):
            self.change()
        atomic_write(keyfile,private_pem(self.key))
        with closing(self.flow.cohort.connect("rw")) as db, db:
            db.execute("UPDATE members SET proof=? WHERE owner=?", (b"invalid",binding(SECRET,A)))
        with self.assertRaises(InvalidSignature):
            self.flow.act(A,"status",100)
        with self.assertRaises(InvalidSignature):
            self.change()

    def test_cold_recovery_from_previous_snapshot_matches_original_incarnation(self):
        self.assertIn(LEDGER,PILOT_DATABASES)
        self.active={(A,100),(B,201),(C,300)}
        with self.assertRaises(ValueError):
            self.change()
        self.assertEqual(self.change(subset=True),1)
        self.assertEqual(self.flow.act(A,"status",100)["state"],"active")
        self.assertEqual(self.flow.act(B,"status",201),{"state":"unavailable"})
        with closing(self.flow.cohort.connect("ro")) as db:
            self.assertEqual(db.execute("SELECT original_count FROM cohort").fetchone(),(2,))
