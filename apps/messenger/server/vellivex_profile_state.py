# SPDX-License-Identifier: GPL-3.0-or-later
"""Opt-in account lineage. No login tokens, raw receipts, email addresses or message keys."""
from contextlib import closing, contextmanager
import hmac
import json
import os
import re
import secrets
import stat
import threading
from typing import NamedTuple

from vellivex_email_state import CHALLENGE_PATTERN, CODE_PATTERN, MAX_ATTEMPTS

LOCAL = re.compile(r"vx_[a-f0-9]{32}\Z")
HEX = re.compile(r"[a-f0-9]{64}\Z")
MAX_PER_OWNER = 16
MAX_RECORDS = 4096
MARKER = "profile-identity-v1"
COLUMNS = "root,version,old,old_ts,target,target_ts,receipt,stage,created"


class Record(NamedTuple):
    root: str
    version: int
    old: str
    old_ts: int
    target: str
    target_ts: int
    receipt: str
    stage: str
    created: int


class ProfileLedger:
    """One writer. The independently fsynced head is checked against SQLite on each launch."""
    def __init__(self, state, allowed, *, prepare=False):
        self.state = state
        self.marker = state.database.with_name(MARKER)
        self.allowed = frozenset(allowed)
        if not all(isinstance(x, str) and LOCAL.fullmatch(x) for x in self.allowed):
            raise ValueError("Only original local profile IDs may be enabled")
        self.lock = threading.RLock()
        if prepare:
            if self.marker.exists() or self.marker.is_symlink() or state.has_profile_ledger():
                raise ValueError("Never initialize over existing profile storage")
            with closing(state._connect()) as db, db:
                db.execute("""CREATE TABLE profile_replacements (
                    root TEXT NOT NULL, version INTEGER NOT NULL, old TEXT NOT NULL UNIQUE,
                    old_ts INTEGER NOT NULL, target TEXT NOT NULL UNIQUE, target_ts INTEGER NOT NULL,
                    receipt TEXT NOT NULL UNIQUE, stage TEXT NOT NULL, created INTEGER NOT NULL,
                    PRIMARY KEY(root,version)) WITHOUT ROWID""")
                self._seal(db)
        self.checkpoint()

    def _head(self, rows):
        message = json.dumps(rows, separators=(",", ":"), ensure_ascii=True).encode("ascii")
        return hmac.digest(self.state.identity_secret, b"profile-chain-v1\0" + message, "sha256").hex()

    def _records(self, db):
        rows = [Record(*r) for r in db.execute(f"SELECT {COLUMNS} FROM profile_replacements ORDER BY root,version")]
        latest, used, receipts = {}, set(), set()
        if len(rows) > MAX_RECORDS:
            raise ValueError("Profile ledger exceeds capacity")
        for row in rows:
            prior = latest.get(row.root)
            if (not all(isinstance(x, str) and LOCAL.fullmatch(x) for x in (row.old, row.root, row.target))
                    or not all(type(x) is int and 0 < x < 10**13 for x in (row.created, row.old_ts, row.version))
                    or row.version > MAX_PER_OWNER or not isinstance(row.receipt, str)
                    or not HEX.fullmatch(row.receipt) or row.receipt in receipts
                    or row.stage not in ("pending", "reserved", "complete")
                    or type(row.target_ts) is not int or not 0 <= row.target_ts < 10**13
                    or (row.target_ts == 0) != (row.stage == "pending")
                    or row.old == row.target or row.target in used
                    or (not prior and (row.version != 1 or row.root != row.old or row.old in used))
                    or (prior and (prior.stage != "complete" or row.version != prior.version + 1
                                   or row.old != prior.target or row.old_ts != prior.target_ts))):
                raise ValueError("Invalid profile history")
            used.update((row.old, row.target))
            latest[row.root] = row
            receipts.add(row.receipt)
        return rows

    def _verify(self, db):
        rows = self._records(db)
        fd = os.open(self.marker, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as file:
            info = os.fstat(file.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_uid != os.geteuid()
                    or info.st_mode & 0o077 or not hmac.compare_digest(file.read(65), self._head(rows).encode())):
                raise ValueError("Profile storage and trusted checkpoint disagree")
        return rows

    def _seal(self, db):
        head = self._head(self._records(db))
        temporary = self.marker.with_name(MARKER + "." + secrets.token_hex(12))
        fd = os.open(temporary, os.O_CREAT | os.O_WRONLY | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        try:
            with os.fdopen(fd, "wb") as file:
                file.write(head.encode())
                file.flush()
                os.fsync(file.fileno())
            os.replace(temporary, self.marker)
            fd = os.open(self.marker.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
        finally:
            temporary.unlink(missing_ok=True)

    @contextmanager
    def _write(self):
        # A crash between fsync and commit deliberately leaves a mismatched marker.
        # Recovery requires a verified snapshot. Never infer or reset a missing marker.
        with self.lock, closing(self.state._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            before = self._verify(db)
            yield db
            if before != self._records(db):
                self._seal(db)

    def checkpoint(self):
        with self.lock, closing(self.state._connect()) as db:
            rows = self._verify(db)
            return {"version": 1, "head": self._head(rows), "entries": [list(r) for r in rows]}

    def restore(self, payload, expected_head):
        # Only for a fresh offline broker. Its full encrypted archive digest must
        # also have been verified independently before importing any ledger.
        if (not isinstance(payload, dict) or set(payload) != {"version", "head", "entries"}
                or type(payload["version"]) is not int or payload["version"] != 1
                or not isinstance(payload["entries"], list) or len(payload["entries"]) > MAX_RECORDS
                or not isinstance(expected_head, str) or not HEX.fullmatch(expected_head)
                or expected_head != payload["head"] or not hmac.compare_digest(expected_head, self._head(payload["entries"]))):
            raise ValueError("Wrong profile backup or trusted head")
        with self._write() as db:
            if self._records(db) or db.execute("SELECT 1 FROM challenges").fetchone():
                raise ValueError("Profile history can only be restored into an empty broker")
            for row in payload["entries"]:
                if not isinstance(row, list) or len(row) != len(Record._fields):
                    raise ValueError("Invalid profile backup")
                db.execute("INSERT INTO profile_replacements VALUES(?,?,?,?,?,?,?,?,?)", row)
            if [list(r) for r in self._records(db)] != payload["entries"]:
                raise ValueError("Noncanonical profile backup")
            if db.execute("""SELECT 1 FROM erasure_authorizations a JOIN profile_replacements p
                         ON a.localpart=p.old OR (a.localpart=p.target AND p.stage!='complete')
                         OR lower(hex(a.credential_hash))=p.receipt OR lower(hex(a.previous_digest))=p.receipt""").fetchone():
                raise ValueError("Profile and closure ledgers disagree")

    @staticmethod
    def frozen(db, localpart):
        return bool(db.execute("""SELECT 1 FROM profile_replacements
            WHERE old=? OR (target=? AND stage!='complete')""", (localpart, localpart)).fetchone())

    @staticmethod
    def has_receipt(db, digest):
        return bool(db.execute("SELECT 1 FROM profile_replacements WHERE receipt=?", (digest.hex(),)).fetchone())

    def current(self, root):
        with self.lock, closing(self.state._connect()) as db:
            rows = self._verify(db)
            if any(r.target == root for r in rows):
                raise ValueError("Profile identities cannot be reused")
            latest = next((r for r in reversed(rows) if r.root == root), None)
            # During transition return the frozen original so challenge issuance
            # fails as for an ordinary closed account, without exposing progress.
            return latest.target if latest and latest.stage == "complete" else root

    def _owner(self, db, localpart, registered=None, *, require_ts=False):
        rows = self._verify(db)
        if self.frozen(db, localpart):
            raise ValueError("Retired or reserved profile")
        row = next((r for r in rows if r.target == localpart), None)
        if row is None:
            return localpart, registered, 0
        if require_ts and (type(registered) is not int or registered != row.target_ts):
            raise ValueError("Profile registration does not match")
        original = next(r for r in rows if r.root == row.root)
        return row.root, original.old_ts, row.version

    def original(self, localpart):
        with self.lock, closing(self.state._connect()) as db:
            return self._owner(db, localpart)[0]

    def valid_login(self, localpart, registered):
        with self.lock, closing(self.state._connect()) as db:
            try:
                self._owner(db, localpart, registered, require_ts=True)
                return True
            except ValueError:
                return False

    def billing_owner(self, user, registered, *, closing_account=False):
        localpart, domain = user[1:].split(":", 1)
        if not user.startswith("@") or not LOCAL.fullmatch(localpart) or not domain:
            raise ValueError("Invalid billing identity")
        with self.lock, closing(self.state._connect()) as db:
            root, ts, _ = self._owner(db, localpart, registered, require_ts=not closing_account)
            if closing_account and not db.execute("""SELECT 1 FROM erasure_authorizations
                  WHERE localpart=? AND state IN ('pending','complete')""", (localpart,)).fetchone():
                raise ValueError("Account closure must be authorized first")
            return "@" + root + ":" + domain, ts

    def eligible(self, localpart):
        with self.lock, closing(self.state._connect()) as db:
            if self.state._closed(db, localpart):
                return False
            root, _, version = self._owner(db, localpart)
            return root in self.allowed and version < MAX_PER_OWNER and self._available(db, localpart)

    @staticmethod
    def _available(db, localpart):
        return (not db.execute("SELECT 1 FROM erasure_authorizations WHERE localpart=? AND state!='unarmed'",
                               (localpart,)).fetchone()
                and db.execute("SELECT count(*) FROM profile_replacements").fetchone()[0] < MAX_RECORDS)

    def binding(self, localpart, registered, device, access_id):
        with self.lock, closing(self.state._connect()) as db:
            root, _, version = self._owner(db, localpart, registered, require_ts=True)
            return json.dumps([root, version, localpart, registered, device, access_id], separators=(",", ":"))

    def begin(self, localpart, registered, binding, challenge, code, credential, target):
        digest = self.state.credential_hash(credential)
        if (not digest or not isinstance(code, str) or not CODE_PATTERN.fullmatch(code)
                or not isinstance(challenge, str) or not CHALLENGE_PATTERN.fullmatch(challenge)):
            return False
        with self._write() as db:
            now = int(self.state.now())
            if self.state._closed(db, localpart) or not self._available(db, localpart):
                return False
            root, _, version = self._owner(db, localpart, registered, require_ts=True)
            if root not in self.allowed or version >= MAX_PER_OWNER:
                return False
            row = db.execute("""SELECT code_hash FROM challenges WHERE id=? AND localpart=? AND
                 purpose='replace_v1' AND state='ready' AND device_hash=? AND expires_at>? AND attempts<?""",
                 (challenge, localpart, self.state._digest("replace-device-v1", binding.encode()),
                  now, MAX_ATTEMPTS)).fetchone()
            if not row:
                return False
            db.execute("UPDATE challenges SET attempts=attempts+1 WHERE id=?", (challenge,))
            if (not hmac.compare_digest(row[0], self.state._code_digest(challenge, code))
                    or self.has_receipt(db, digest) or db.execute("""SELECT 1 FROM erasure_authorizations
                         WHERE credential_hash=? OR previous_digest=? OR localpart=?""", (digest, digest, target)).fetchone()
                    or db.execute("SELECT 1 FROM challenges WHERE localpart=?", (target,)).fetchone()
                    or self.state._closed(db, target)):
                return False
            db.execute("INSERT INTO profile_replacements VALUES (?,?,?,?,?,0,?,'pending',?)",
                       (root, version+1, localpart, registered, target, digest.hex(), now))
            db.execute("UPDATE challenges SET state='retired' WHERE localpart=?", (localpart,))
            db.execute("DELETE FROM contact_profiles WHERE owner=?", (localpart,))
            db.execute("UPDATE contact_claims SET owner=NULL, created_at=0 WHERE owner=?", (localpart,))
            db.execute("DELETE FROM view_once_receipts WHERE owner=?", (self.state._view_owner(localpart),))
            return True

    def status(self, credential):
        digest = self.state.credential_hash(credential)
        if not digest:
            return None
        with self.lock, closing(self.state._connect()) as db:
            rows = self._verify(db)
            row = next((r for r in rows if r.receipt == digest.hex()), None)
            return ("complete" if row.stage == "complete" else "pending") if row else None

    def pending(self):
        with self.lock, closing(self.state._connect()) as db:
            return [r for r in self._verify(db) if r.stage != "complete"]

    def advance(self, row, registered):
        if type(registered) is not int or registered <= 0 or row.stage not in ("pending", "reserved"):
            raise ValueError("Invalid profile transition")
        if row.stage == "reserved" and registered != row.target_ts:
            raise ValueError("Profile registration changed")
        stage = "reserved" if row.stage == "pending" else "complete"
        with self._write() as db:
            if row not in self._records(db):
                raise ValueError("Stale profile operation")
            db.execute("UPDATE profile_replacements SET stage=?,target_ts=? WHERE old=?",
                       (stage, registered, row.old))
        return row._replace(stage=stage, target_ts=registered)


def verified_profiles(directory, identity_secret):
    """Read-only view for the two offline billing reconciliation tools."""
    import sqlite3
    from types import SimpleNamespace
    path = directory / "email.sqlite"
    marker = directory / MARKER
    def connect():
        return sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    if not path.exists() and not marker.exists():
        return {}
    with closing(connect()) as db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE name='profile_replacements'").fetchone():
            if marker.exists() or marker.is_symlink():
                raise ValueError("Missing profile ledger")
            return {}
    state = SimpleNamespace(_connect=connect, database=path, identity_secret=identity_secret)
    ledger = ProfileLedger(state, ())
    identities = {}
    for raw in ledger.checkpoint()["entries"]:
        row = Record(*raw)
        if row.stage != "complete":
            raise ValueError("Complete profile retirement before reconciling billing")
        original_ts = identities[row.root][0] if row.root in identities else row.old_ts
        identities[row.root] = (original_ts, row.target, row.target_ts)
    return identities
