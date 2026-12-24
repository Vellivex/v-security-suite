# SPDX-License-Identifier: GPL-3.0-or-later
"""Persistent one-use email challenges for the isolated Messenger alpha."""

from contextlib import closing
from dataclasses import dataclass, field
import base64
import hashlib
import hmac
from ipaddress import IPv6Address, ip_address, ip_network
import os
from pathlib import Path
import re
import secrets
import sqlite3
import stat
import time

from vellivex_contact_state import ContactBook

CODE_TTL = 600
RESEND_DELAY = 60
MAX_ATTEMPTS = 5
DAY_SECONDS = 24 * 60 * 60
MONTH_SECONDS = 31 * DAY_SECONDS
VIEW_ONCE_DAYS = 30
VIEW_ONCE_ACCOUNT_LIMIT = 4096
VIEW_ONCE_TOTAL_LIMIT = 262144
CLOSURE_ACTIONS = ("close", "close_with_uploads")
ERASURE_ACTIONS = ("enroll", "revoke", *CLOSURE_ACTIONS)
CHALLENGE_PATTERN = re.compile(r"[A-Za-z0-9_-]{43}\Z")
CODE_PATTERN = re.compile(r"[0-9]{8}\Z")
LOCAL_PATTERN = re.compile(r"[a-z0-9.!#$%&'*+/=?^_{}|~-]{1,64}\Z")
DOMAIN_PATTERN = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\Z")


class InvalidEmail(Exception):
    pass


class AccountClosed(Exception):
    pass


class RateLimited(Exception):
    pass


class CapacityExhausted(RateLimited):
    def __init__(self, retry_after: int):
        super().__init__()
        self.retry_after = retry_after


def signup_limits(config: dict, *, development=False) -> tuple[str, dict]:
    mode = config.get("signup_mode", "invite")
    if mode not in ("invite", "public") or (development and mode != "invite"):
        raise ValueError("Public email signup is available only with explicitly configured SMTP mode")
    public = mode == "public"
    bounds = {
        "day_limit": (5, 80) if public else (50, 200 if development else 100),
        "month_limit": (2400 if public else None, 2400),
        "ip_hour_limit": (4, 6) if public else (6, 200 if development else 40),
        "email_hour_limit": (2 if public else 3, 3),
    }
    limits = {}
    for name, (default, maximum) in bounds.items():
        value = config.get(name, default)
        if (name not in config and value is None) or (type(value) is int and 1 <= value <= maximum):
            limits[name] = value
        else:
            raise ValueError(f"Messenger {name} must be between 1 and {maximum}")
    return mode, limits


def client_bucket(value: object) -> str:
    try:
        address = ip_address(value) if isinstance(value, str) and "%" not in value else None
    except ValueError:
        address = None
    if isinstance(address, IPv6Address):
        if address.ipv4_mapped:
            return str(address.ipv4_mapped)
        return str(ip_network((address, 64), strict=False))
    return str(address) if address is not None else "unknown"


class AddressBudget:
    """Admission before SQLite, scoped to the single Synapse process."""

    def __init__(self, *, per_address=20, total=120, now=time.monotonic):
        self.per_address = per_address
        self.total = total
        self.now = now
        self.ends_at = 0
        self.count = 0
        self.address_counts = {}

    def admit(self, address: str) -> None:
        now = self.now()
        if now >= self.ends_at:
            self.ends_at = now + 60
            self.count = 0
            self.address_counts.clear()
        address_count = self.address_counts.get(address, 0)
        if self.count >= self.total or address_count >= self.per_address:
            raise RateLimited
        self.count += 1
        self.address_counts[address] = address_count + 1


def normalize_email(value: object) -> str:
    if not isinstance(value, str):
        raise InvalidEmail
    email = value.strip().lower()
    if len(email) > 254 or email.count("@") != 1:
        raise InvalidEmail
    local, domain = email.split("@")
    if (
        not LOCAL_PATTERN.fullmatch(local)
        or local.startswith(".")
        or local.endswith(".")
        or ".." in local
        or not DOMAIN_PATTERN.fullmatch(domain)
    ):
        raise InvalidEmail
    return email


@dataclass(frozen=True)
class Challenge:
    id: str
    code: str = field(repr=False)
    expires_at: int
    purpose: str = "login"


class EmailState:
    def __init__(self, database: Path, otp_secret: bytes, identity_secret: bytes, *,
                 ip_hour_limit=6, email_hour_limit=3, day_limit=50, month_limit=None, now=time.time):
        self.database = database
        self.contacts = ContactBook(self)
        self.profiles = None
        self.otp_secret = otp_secret
        self.identity_secret = identity_secret
        self.ip_hour_limit = ip_hour_limit
        self.email_hour_limit = email_hour_limit
        self.day_limit = day_limit
        self.month_limit = month_limit
        self.now = now
        database.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        parent = database.parent.lstat()
        if not stat.S_ISDIR(parent.st_mode) or parent.st_mode & 0o077 or parent.st_uid != os.geteuid():
            raise PermissionError("Messenger database needs a private directory owned by the process")
        fd = os.open(database, os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
        try:
            metadata = os.fstat(fd)
            if (not stat.S_ISREG(metadata.st_mode) or metadata.st_mode & 0o077
                    or metadata.st_uid != os.geteuid() or metadata.st_nlink != 1):
                raise PermissionError("Messenger database needs a private, regular file")
        finally:
            os.close(fd)
        for suffix in ("-wal", "-shm", "-journal"):
            sidecar = Path(str(database) + suffix)
            try:
                metadata = sidecar.lstat()
            except FileNotFoundError:
                continue
            if (not stat.S_ISREG(metadata.st_mode) or metadata.st_mode & 0o077
                    or metadata.st_uid != os.geteuid() or metadata.st_nlink != 1):
                raise PermissionError("Messenger database sidecars must be private, regular files")
        with closing(self._connect()) as db, db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS challenges (
                    id TEXT PRIMARY KEY,
                    email_hash BLOB NOT NULL,
                    ip_hash BLOB NOT NULL,
                    localpart TEXT NOT NULL,
                    code_hash BLOB NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0
                );
                CREATE INDEX IF NOT EXISTS challenge_email ON challenges(email_hash, created_at);
                CREATE INDEX IF NOT EXISTS challenge_ip ON challenges(ip_hash, created_at);
                CREATE INDEX IF NOT EXISTS challenge_time ON challenges(created_at);
            """)
            db.execute("BEGIN IMMEDIATE")
            db.execute("CREATE TABLE IF NOT EXISTS view_once_generation (id INTEGER PRIMARY KEY CHECK(id=1), secret BLOB NOT NULL, latest_day INTEGER NOT NULL)")
            db.execute("INSERT OR IGNORE INTO view_once_generation VALUES(1, ?, ?)", (secrets.token_bytes(32), int(self.now()) // DAY_SECONDS))
            db.execute("""CREATE TABLE IF NOT EXISTS view_once_receipts
                       (owner BLOB NOT NULL, claim BLOB NOT NULL, day INTEGER NOT NULL, PRIMARY KEY(owner, claim)) WITHOUT ROWID""")
            db.execute("CREATE INDEX IF NOT EXISTS view_once_day ON view_once_receipts(day)")
            columns = {row[1] for row in db.execute("PRAGMA table_info(challenges)")}
            if "purpose" not in columns:
                db.execute("ALTER TABLE challenges ADD COLUMN purpose TEXT NOT NULL DEFAULT 'login'")
                db.execute("ALTER TABLE challenges ADD COLUMN device_hash BLOB")
            db.execute("""CREATE TABLE IF NOT EXISTS erasure_authorizations (
                localpart TEXT PRIMARY KEY, credential_hash BLOB UNIQUE, state TEXT NOT NULL,
                confirmation_id TEXT, retry_at INTEGER NOT NULL DEFAULT 0, retries INTEGER NOT NULL DEFAULT 0)""")
            db.execute("""CREATE TABLE IF NOT EXISTS erasure_restore_queue (
                localpart TEXT PRIMARY KEY, receipt_state TEXT NOT NULL)""")
            if "previous_digest" not in {r[1] for r in db.execute("PRAGMA table_info(erasure_authorizations)")}:
                db.execute("ALTER TABLE erasure_authorizations ADD COLUMN previous_digest BLOB")
            if "erase_uploads" not in {r[1] for r in db.execute("PRAGMA table_info(erasure_authorizations)")}:
                db.execute("ALTER TABLE erasure_authorizations ADD COLUMN erase_uploads INTEGER NOT NULL DEFAULT 0")
            db.execute("""CREATE INDEX IF NOT EXISTS erasure_upload_checks ON erasure_authorizations(retry_at, localpart)
                          WHERE erase_uploads=1 AND state='complete'""")
            db.execute("CREATE UNIQUE INDEX IF NOT EXISTS erasure_previous ON erasure_authorizations(previous_digest)")
            self.contacts.install(db)
            if not db.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'mail_attempts'").fetchone():
                db.execute("CREATE TABLE mail_attempts (created_at INTEGER NOT NULL)")
                db.execute("CREATE INDEX mail_attempt_times ON mail_attempts(created_at)")
                # Account for still-present requests on upgrade without copying address or challenge data.
                db.execute("INSERT INTO mail_attempts SELECT created_at FROM challenges WHERE created_at > ?",
                           (int(self.now()) - MONTH_SECONDS,))
            self._prune(db, int(self.now()))

    def _connect(self) -> sqlite3.Connection:
        return sqlite3.connect(self.database, timeout=3)

    def _digest(self, purpose: str, value: bytes) -> bytes:
        return hmac.digest(self.otp_secret, purpose.encode("ascii") + b"\0" + value, hashlib.sha256)

    def localpart_for(self, email: str) -> str:
        root = self.original_localpart(email)
        return root if self.profiles is None else self.profiles.current(root)

    def original_localpart(self, email: str) -> str:
        identity = hmac.digest(self.identity_secret, b"matrix-localpart-v1\0" + email.encode("ascii"), hashlib.sha256)
        return "vx_" + identity.hex()[:32]

    def _code_digest(self, challenge: str, code: str) -> bytes:
        return self._digest("email-code-v1", f"{challenge}:{code}".encode("ascii"))

    @staticmethod
    def _prune(db, now: int) -> None:
        db.execute("UPDATE view_once_generation SET latest_day=max(latest_day,?) WHERE id=1", (now // DAY_SECONDS,))
        db.execute("DELETE FROM view_once_receipts WHERE day<=?", (now // DAY_SECONDS - VIEW_ONCE_DAYS,))
        db.execute("DELETE FROM challenges WHERE created_at <= ?", (now - DAY_SECONDS,))
        db.execute("DELETE FROM mail_attempts WHERE created_at <= ?", (now - MONTH_SECONDS,))

    def prune(self) -> None:
        with closing(self._connect()) as db, db:
            self._prune(db, int(self.now()))

    @staticmethod
    def _capacity_wait(db, now: int, period: int, limit: int) -> int:
        cutoff = now - period
        count = db.execute("SELECT count(*) FROM mail_attempts WHERE created_at > ?", (cutoff,)).fetchone()[0]
        if count < limit:
            return 0
        next_expiry = db.execute(
            "SELECT created_at FROM mail_attempts WHERE created_at > ? ORDER BY created_at LIMIT 1 OFFSET ?",
            (cutoff, count - limit),
        ).fetchone()[0]
        return next_expiry + period - now

    def issue(self, email: str, client_address: str, purpose="login", device_id=None) -> Challenge:
        replacement = self.profiles is not None and purpose == "replace_v1"
        if ((not replacement and purpose not in ("login", "device_logout", *ERASURE_ACTIONS)) or
                (purpose != "login" and not device_id)):
            raise ValueError("Invalid challenge purpose")
        now = int(self.now())
        email_bytes = email.encode("ascii")
        email_hash = self._digest("email-address-v1", email_bytes)
        ip_hash = self._digest("request-address-v1", client_address.encode("utf-8"))
        localpart = self.localpart_for(email)
        domain = "device-logout-v1" if purpose == "device_logout" else "erasure-device-v1"
        if replacement:
            domain = "replace-device-v1"
        device_hash = self._digest(domain, device_id.encode()) if device_id else None
        challenge = Challenge(secrets.token_urlsafe(32), f"{secrets.randbelow(100_000_000):08}", now + CODE_TTL, purpose)
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            self._prune(db, now)
            if self._closed(db, localpart):
                raise AccountClosed
            retry_after = self._capacity_wait(db, now, DAY_SECONDS, self.day_limit)
            if self.month_limit is not None:
                retry_after = max(retry_after, self._capacity_wait(db, now, MONTH_SECONDS, self.month_limit))
            if retry_after:
                db.commit()
                raise CapacityExhausted(retry_after)
            email_count, last_request = db.execute(
                "SELECT count(*), max(created_at) FROM challenges WHERE email_hash = ? AND created_at > ?",
                (email_hash, now - 3600),
            ).fetchone()
            ip_count = db.execute(
                "SELECT count(*) FROM challenges WHERE ip_hash = ? AND created_at > ?",
                (ip_hash, now - 3600),
            ).fetchone()[0]
            if (
                email_count >= self.email_hour_limit
                or (last_request is not None and last_request > now - RESEND_DELAY)
                or ip_count >= self.ip_hour_limit
            ):
                db.commit()
                raise RateLimited
            if replacement:
                db.execute("""UPDATE challenges SET state='retired' WHERE localpart=? AND purpose='replace_v1'
                              AND state IN ('pending','ready')""", (localpart,))
            if purpose in CLOSURE_ACTIONS:
                # Switching scope from this device must invalidate its older code
                # before the client replaces that request's recovery receipt.
                db.execute("""UPDATE challenges SET state='retired' WHERE localpart=? AND device_hash=?
                              AND purpose IN ('close','close_with_uploads') AND purpose<>?
                              AND state IN ('pending','ready')""", (localpart, device_hash, purpose))
            db.execute(
                """INSERT INTO challenges
                (id, email_hash, ip_hash, localpart, code_hash, created_at, expires_at, state, purpose, device_hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)""",
                (challenge.id, email_hash, ip_hash, localpart,
                 self._code_digest(challenge.id, challenge.code), now, challenge.expires_at, purpose, device_hash),
            )
            db.execute("INSERT INTO mail_attempts VALUES (?)", (now,))
        return challenge

    def set_delivery(self, challenge: str, sent: bool) -> None:
        with closing(self._connect()) as db, db:
            db.execute(
                "UPDATE challenges SET state = ? WHERE id = ? AND state = 'pending'",
                ("ready" if sent else "retired", challenge),
            )

    def consume(self, challenge: object, code: object) -> str | None:
        if not isinstance(challenge, str) or not CHALLENGE_PATTERN.fullmatch(challenge):
            return None
        if not isinstance(code, str) or not CODE_PATTERN.fullmatch(code):
            return None
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute(
                "SELECT localpart, code_hash, expires_at, state, attempts FROM challenges WHERE id = ? AND purpose = 'login'",
                (challenge,),
            ).fetchone()
            if not row:
                return None
            localpart, code_hash, expires_at, state, attempts = row
            if self._closed(db, localpart) or state != "ready" or expires_at <= int(self.now()) or attempts >= MAX_ATTEMPTS:
                return None
            accepted = hmac.compare_digest(code_hash, self._code_digest(challenge, code))
            db.execute(
                "UPDATE challenges SET state = ?, attempts = attempts + 1 WHERE id = ?",
                ("used" if accepted else "ready", challenge),
            )
            if accepted:
                return localpart
            return None

    def consume_device_logout(self, localpart, binding, challenge, code):
        """A sign-out code is valid once for a particular requester, token and target."""
        if not isinstance(challenge, str) or not CHALLENGE_PATTERN.fullmatch(challenge):
            return False
        if not isinstance(code, str) or not CODE_PATTERN.fullmatch(code):
            return False
        device_hash = self._digest("device-logout-v1", binding.encode())
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute(
                """SELECT code_hash FROM challenges
                   WHERE id=? AND localpart=? AND device_hash=? AND purpose='device_logout'
                   AND state='ready' AND expires_at>? AND attempts<?""",
                (challenge, localpart, device_hash, int(self.now()), MAX_ATTEMPTS),
            ).fetchone()
            if not row or self._closed(db, localpart):
                return False
            ok = hmac.compare_digest(row[0], self._code_digest(challenge, code))
            db.execute("UPDATE challenges SET attempts=attempts+1, state=? WHERE id=?",
                       ("used" if ok else "ready", challenge))
            return ok

    def _closed(self, db, localpart):
        if self.profiles is not None and self.profiles.frozen(db, localpart):
            return True
        return db.execute(
            "SELECT 1 FROM erasure_authorizations WHERE localpart=? AND state IN ('pending','complete')",
            (localpart,),
        ).fetchone() is not None

    def credential_hash(self, value):
        if not isinstance(value, str) or not CHALLENGE_PATTERN.fullmatch(value):
            return None
        raw = base64.urlsafe_b64decode(value + "=")
        if len(raw) != 32 or base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii") != value:
            return None
        return hmac.digest(self.identity_secret, b"account-erasure-capability-v1\0" + raw, hashlib.sha256)

    def confirm_erasure(self, localpart, device_id, action, challenge, code, credential):
        if action not in ERASURE_ACTIONS or not isinstance(challenge, str) or not CHALLENGE_PATTERN.fullmatch(challenge):
            return None
        if not isinstance(code, str) or not CODE_PATTERN.fullmatch(code):
            return None
        digest = self.credential_hash(credential) if action != "revoke" else None
        if action != "revoke" and digest is None:
            return None
        device_hash = self._digest("erasure-device-v1", device_id.encode())
        closes_account = action in CLOSURE_ACTIONS
        status = "pending" if closes_account else {"enroll": "armed", "revoke": "unarmed"}[action]
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute(
                """SELECT code_hash, expires_at, state, attempts FROM challenges
                   WHERE id=? AND localpart=? AND purpose=? AND device_hash=?""",
                (challenge, localpart, action, device_hash),
            ).fetchone()
            if not row or self._closed(db, localpart):
                return None
            expected, expires_at, stage, attempts = row
            valid_code = hmac.compare_digest(expected, self._code_digest(challenge, code))
            if stage == "used":
                receipt = db.execute(
                    """SELECT credential_hash FROM erasure_authorizations
                       WHERE localpart=? AND confirmation_id=? AND state=?""", (localpart, challenge, status),
                ).fetchone()
                return status if valid_code and receipt and receipt[0] == digest else None
            if stage != "ready" or attempts >= MAX_ATTEMPTS or expires_at <= int(self.now()):
                return None
            db.execute("UPDATE challenges SET attempts=attempts+1 WHERE id=?", (challenge,))
            if not valid_code:
                return None
            if digest and self.profiles is not None and self.profiles.has_receipt(db, digest):
                return None
            if digest and db.execute(
                "SELECT 1 FROM erasure_authorizations WHERE credential_hash=? AND localpart<>?", (digest, localpart),
            ).fetchone():
                return None
            if digest is not None and db.execute(
                    """SELECT 1 FROM erasure_authorizations WHERE (credential_hash=? OR previous_digest=?)
                       AND (localpart<>? OR ?)""", (digest, digest, localpart, closes_account)).fetchone():
                return None
            if closes_account:
                # A pre-existing emergency grant may have already been triggered offline.
                db.execute("""UPDATE erasure_authorizations SET previous_digest=credential_hash
                           WHERE localpart=? AND state='armed'""", (localpart,))
            db.execute("""INSERT INTO erasure_authorizations(localpart, credential_hash, state, confirmation_id, erase_uploads)
                          VALUES(?,?,?,?,?) ON CONFLICT(localpart) DO UPDATE SET
                          credential_hash=excluded.credential_hash, state=excluded.state,
                          confirmation_id=excluded.confirmation_id, erase_uploads=excluded.erase_uploads, retry_at=0""",
                       (localpart, digest, status, challenge, action == "close_with_uploads"))
            if closes_account:
                # Never issue a reusable armed grant. Consent commits immediate closure.
                db.execute("DELETE FROM challenges WHERE localpart=?", (localpart,))
                return status
            db.execute("UPDATE challenges SET state='used' WHERE id=?", (challenge,))
            # A previous consent code must never undo a later change of mind.
            db.execute("""UPDATE challenges SET state='retired' WHERE localpart=? AND id<>?
                          AND purpose<>'login' AND state IN ('ready','pending')""", (localpart, challenge))
            return status

    def erasure_status(self, localpart, credential=None):
        with closing(self._connect()) as db:
            row = db.execute("SELECT state, credential_hash, previous_digest FROM erasure_authorizations WHERE localpart=?", (localpart,)).fetchone()
        if row is None or (credential is not None and
                           not any(hmac.compare_digest(d, self.credential_hash(credential) or b"") for d in row[1:] if d)):
            return "unarmed"
        return row[0]

    def lookup_credential(self, credential):
        digest = self.credential_hash(credential)
        if digest is None:
            return None
        with closing(self._connect()) as db:
            return db.execute("SELECT localpart, state FROM erasure_authorizations WHERE credential_hash=? "
                              "OR (state IN ('pending','complete') AND previous_digest=?)", (digest, digest)).fetchone()

    def request_erasure(self, localpart, credential):
        # Re-check after privilege checks: an intervening revocation or rotation wins.
        digest = self.credential_hash(credential)
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT state FROM erasure_authorizations WHERE localpart=? AND credential_hash=?",
                             (localpart, digest)).fetchone()
            if row is None:
                return None
            if row[0] == "armed":
                db.execute("UPDATE erasure_authorizations SET state='pending', confirmation_id=NULL WHERE localpart=?", (localpart,))
                db.execute("DELETE FROM challenges WHERE localpart=?", (localpart,))
                return "pending"
            return row[0]

    def pending_erasures(self):
        with closing(self._connect()) as db:
            return [row[0] for row in db.execute("""SELECT localpart FROM erasure_authorizations
                        WHERE state='pending' AND retry_at<=? AND localpart NOT IN (SELECT localpart FROM erasure_restore_queue)
                        ORDER BY retry_at,localpart LIMIT 8""", (int(self.now()),))]

    def erases_uploads(self, localpart):
        with closing(self._connect()) as db:
            return db.execute("""SELECT 1 FROM erasure_authorizations WHERE localpart=? AND erase_uploads=1
                                 AND state IN ('pending','complete')""", (localpart,)).fetchone() is not None

    def completed_upload_checks(self):
        # An upload already accepted by Synapse may finish after session revocation.
        # Revisit only explicitly consented accounts, in bounded batches.
        now = int(self.now())
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            rows = db.execute("""SELECT localpart FROM erasure_authorizations WHERE state='complete'
                                 AND erase_uploads=1 AND retry_at<=? ORDER BY retry_at, localpart LIMIT 16""", (now,)).fetchall()
            db.executemany("UPDATE erasure_authorizations SET retry_at=? WHERE localpart=?",
                           ((now + 300, localpart) for (localpart,) in rows))
            return [localpart for (localpart,) in rows]

    def begin_erasure_attempt(self, localpart):
        with closing(self._connect()) as db, db:
            now = int(self.now())
            # Spread repeated service failures, while resuming after a crash without a client.
            return db.execute("""UPDATE erasure_authorizations
                SET retry_at=? + min(3600, 60 * (1 << min(retries,6))), retries=min(retries+1,7)
                WHERE localpart=? AND state='pending' AND retry_at<=?
                AND localpart NOT IN (SELECT localpart FROM erasure_restore_queue)""", (now, localpart, now)).rowcount == 1

    @staticmethod
    def _view_epoch(secret, day):
        digest = hmac.digest(secret, b"view-once-epoch-v1\0" + str(day).encode("ascii"), "sha256")
        return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")

    def view_epoch(self):
        # This database is deliberately excluded from portable backups. The new random
        # generation after a supported server restore rejects every pre-restore envelope.
        day = int(self.now()) // DAY_SECONDS
        with closing(self._connect()) as db, db:
            db.execute("UPDATE view_once_generation SET latest_day=max(latest_day,?) WHERE id=1", (day,))
            secret, latest = db.execute("SELECT secret,latest_day FROM view_once_generation WHERE id=1").fetchone()
            if latest != day:
                raise RuntimeError("View-once time is unavailable")
            return self._view_epoch(secret, day)

    def _view_owner(self, localpart):
        return hmac.digest(self.identity_secret, b"view-once-owner-v1\0" + localpart.encode("ascii"), "sha256")

    def claim_view(self, localpart, epoch, token):
        if not all(isinstance(value, str) and CHALLENGE_PATTERN.fullmatch(value) for value in (epoch, token)):
            return False
        today = int(self.now()) // DAY_SECONDS
        owner = self._view_owner(localpart)
        claim = hmac.digest(self.identity_secret, b"view-once-claim-v1\0" + owner + token.encode("ascii"), "sha256")
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT 1 FROM erasure_authorizations WHERE localpart=? AND state IN ('pending','complete')",
                          (localpart,)).fetchone():
                return False
            secret, latest = db.execute("SELECT secret,latest_day FROM view_once_generation WHERE id=1").fetchone()
            if today < latest:
                return False
            if today > latest:
                db.execute("UPDATE view_once_generation SET latest_day=? WHERE id=1", (today,))
            day = next((day for day in range(today, today - VIEW_ONCE_DAYS, -1)
                        if hmac.compare_digest(epoch, self._view_epoch(secret, day))), None)
            if day is None:
                return False
            db.execute("DELETE FROM view_once_receipts WHERE day<=?", (today - VIEW_ONCE_DAYS,))
            if db.execute("SELECT COUNT(*) FROM view_once_receipts WHERE owner=?", (owner,)).fetchone()[0] >= VIEW_ONCE_ACCOUNT_LIMIT:
                return False
            if db.execute("SELECT COUNT(*) FROM view_once_receipts").fetchone()[0] >= VIEW_ONCE_TOTAL_LIMIT:
                return False
            return db.execute("INSERT OR IGNORE INTO view_once_receipts VALUES(?,?,?)", (owner, claim, day)).rowcount == 1

    def finish_erasure(self, localpart):
        with closing(self._connect()) as db, db:
            db.execute("DELETE FROM view_once_receipts WHERE owner=?", (self._view_owner(localpart),))
            db.execute("UPDATE erasure_authorizations SET state='complete', retry_at=0 WHERE localpart=? AND state='pending'", (localpart,))

    def has_profile_ledger(self):
        with closing(self._connect()) as db:
            return bool(db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='profile_replacements'").fetchone())

    def export_closures(self):
        if self.has_profile_ledger() and self.profiles is None:
            raise ValueError("Profile migration requires a consistent full backup and its trusted checkpoint")
        if self.profiles is not None:
            self.profiles.checkpoint()
        with closing(self._connect()) as db:
            records = []
            for localpart, digest, status, previous, uploads in db.execute(
                """SELECT a.localpart, a.credential_hash, COALESCE(q.receipt_state,a.state), a.previous_digest, a.erase_uploads
                   FROM erasure_authorizations AS a LEFT JOIN erasure_restore_queue AS q USING(localpart)
                   WHERE a.state IN ('pending','complete') ORDER BY a.localpart"""
            ):
                record = [localpart, digest.hex(), status]
                if previous or uploads:
                    record.append(previous.hex() if previous else "")
                if uploads:
                    record.append("uploads-v1")
                records.append(record)
            return records

    def import_closures(self, rows):
        """Restore closure receipts only; an old snapshot cannot re-arm a revoked credential."""
        if not isinstance(rows, list):
            raise ValueError("Invalid erasure closure ledger")
        with closing(self._connect()) as db, db:
            for row in rows:
                if not isinstance(row, list) or len(row) not in (3, 4, 5) or not all(isinstance(value, str) for value in row):
                    raise ValueError("Invalid erasure closure record")
                localpart, digest, status = row[:3]
                uploads = len(row) == 5
                if uploads and row[4] != "uploads-v1":
                    raise ValueError("Invalid erasure closure scope")
                previous = row[3] if len(row) >= 4 else None
                if uploads and previous == "":
                    previous = None
                if (not re.fullmatch(r"vx_[a-f0-9]{32}", localpart) or not re.fullmatch(r"[a-f0-9]{64}", digest)
                        or (previous is not None and (not re.fullmatch(r"[a-f0-9]{64}", previous) or previous == digest))
                        or status not in ("pending", "complete")):
                    raise ValueError("Invalid erasure closure record")
                for value in (digest, previous):
                    if value and db.execute("SELECT 1 FROM erasure_authorizations WHERE credential_hash=? OR previous_digest=?",
                                            (bytes.fromhex(value), bytes.fromhex(value))).fetchone():
                        raise ValueError("Duplicate erasure closure credential")
                # The Matrix database and media may both predate a completed receipt.
                db.execute("INSERT INTO erasure_authorizations(localpart, credential_hash, state, previous_digest, erase_uploads) VALUES(?,?,?,?,?)",
                           (localpart, bytes.fromhex(digest), "pending",
                            bytes.fromhex(previous) if previous else None, uploads))
                db.execute("INSERT INTO erasure_restore_queue VALUES (?,?)", (localpart, status))

    def restored_closures(self):
        with closing(self._connect()) as db:
            return [row[0] for row in db.execute("SELECT localpart FROM erasure_restore_queue ORDER BY localpart LIMIT 16")]

    def finish_restored_closure(self, localpart):
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT receipt_state FROM erasure_restore_queue WHERE localpart=?", (localpart,)).fetchone()
            if row is None:
                return
            db.execute("DELETE FROM view_once_receipts WHERE owner=?", (self._view_owner(localpart),))
            if db.execute("UPDATE erasure_authorizations SET state=?,retry_at=0,retries=0 WHERE localpart=?",
                          (row[0], localpart)).rowcount != 1:
                raise ValueError("Restored closure is missing its authorization")
            db.execute("DELETE FROM erasure_restore_queue WHERE localpart=?", (localpart,))
