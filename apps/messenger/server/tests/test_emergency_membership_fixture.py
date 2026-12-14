# SPDX-License-Identifier: GPL-3.0-or-later
import json
from pathlib import Path
import shutil
import sqlite3
import tempfile
import unittest
from contextlib import closing

import emergency_membership_fixture as fixture
from vellivex_email_state import EmailState
from vellivex_hardened_pilot import FREE_PERIOD, ISSUER, LEDGER, SKU, GrandfatheredAccounts, signing_key
from test_hardened_pilot import claims


class EmergencyFixtureIssuerTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.android = root / "android-issuer"
        fixture.prepare(self.android)
        self.other = root / "other-issuer"
        fixture.prepare(self.other)
        self.server = root / "server"
        self.server.mkdir(mode=0o700)
        database = self.server / "email.sqlite"
        config = {"server_name": "vellivex-dev.local", "listeners": [{"bind_addresses": ["127.0.0.1"]}],
                  "modules": [{"config": {"mode": "dev", "database": str(database)}}]}
        (self.server / "homeserver.yaml").write_text(json.dumps(config))
        for name, value in [("otp-secret", bytes(range(32))), ("identity-secret", bytes(reversed(range(32))))]:
            (self.server / name).write_text(value.hex())
        self.auth = EmailState(database, bytes(range(32)), bytes(reversed(range(32))))
        self.email = "disposable@example.test"
        self.user = "@" + self.auth.localpart_for(self.email) + ":vellivex-dev.local"
        with closing(sqlite3.connect(self.server / "homeserver.sqlite")) as db, db:
            db.execute("CREATE TABLE users (name TEXT, creation_ts INTEGER, deactivated INTEGER, admin INTEGER)")
            db.execute("INSERT INTO users VALUES (?,1,0,0)", (self.user,))

    def test_matching_issuer_signs_the_disposable_accounts_receipt(self):
        fixture.grant(self.server, self.email, self.android)
        cohort = GrandfatheredAccounts(self.server, self.auth.identity_secret)
        receipt = cohort.grant(self.user, 1, 100)
        self.assertEqual(claims(receipt, signing_key(self.android)), [SKU, self.user, "100", str(100 + FREE_PERIOD)])

    def test_existing_different_server_issuer_is_preserved_and_no_grant_is_written(self):
        existing = self.server / ISSUER
        shutil.copy2(self.other / ISSUER, existing)
        original = existing.read_bytes()
        with self.assertRaisesRegex(ValueError, "different Hardened issuer"):
            fixture.grant(self.server, self.email, self.android)
        self.assertEqual(existing.read_bytes(), original)
        self.assertFalse((self.server / LEDGER).exists())

    def test_mismatched_fixture_public_key_is_rejected_before_installation(self):
        public_asset = Path("public") / fixture.ANDROID_ISSUER
        shutil.copyfile(self.other / public_asset, self.android / public_asset)
        with self.assertRaisesRegex(ValueError, "does not match"):
            fixture.grant(self.server, self.email, self.android)
        self.assertFalse((self.server / ISSUER).exists())
        self.assertFalse((self.server / LEDGER).exists())
