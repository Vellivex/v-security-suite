# SPDX-License-Identifier: GPL-3.0-or-later
"""Account-bound offline receipts and the fixed, privately approved Alpha15 cohort."""
import base64
from contextlib import closing, contextmanager
import fcntl
import hmac
import os
import sqlite3
import stat
import tempfile

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

SKU = "vellivex-messenger-hardened"
PERIOD_MAX = 32 * 86_400
FREE_PERIOD = 28 * 86_400
LEDGER = "hardened-grandfather.sqlite"
ISSUER = "hardened-issuer.pem"


def encode(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def ticket(key, owner, expiry, now):
    if not now < expiry <= now + PERIOD_MAX or "\n" in owner:
        raise ValueError("Invalid entitlement period or owner")
    contents = f"{SKU}\n{owner}\n{now}\n{expiry}".encode()
    header = "VXH1." + encode(contents)
    signature = key.sign(header.encode("ascii"), ec.ECDSA(hashes.SHA256()))
    return header + "." + encode(signature)


def pin(key):
    public = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    return base64.b64encode(public).decode("ascii")


def signing_key(directory):
    fd = os.open(directory / ISSUER, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as f:
        checked_file(os.fstat(fd))
        pem = f.read(8193)
    if len(pem) > 8192:
        raise ValueError("Invalid issuer file")
    key = serialization.load_pem_private_key(pem, None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Expected the release P-256 issuer")
    return key


def checked_file(info):
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077
            or info.st_nlink != 1):
        raise ValueError("Expected an owner-only regular file")


def binding(secret, user):
    return hmac.digest(secret, b"messenger-grandfather-v1\0" + user.encode(), "sha256").hex()


def signed_record(freeze, owner, registered):
    return f"VXGF1\n{SKU}\n{freeze}\n{owner}\n{registered}".encode("ascii")


class GrandfatheredAccounts:
    def __init__(self, directory, secret):
        self.data = directory
        self.db = directory / LEDGER
        self.secret = secret

    @contextmanager
    def locked(self):
        fd = os.open(self.data, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            info = os.fstat(fd)
            if info.st_uid != os.geteuid() or info.st_mode & 0o077:
                raise ValueError("Expected the private Synapse data directory")
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield fd
        finally:
            os.close(fd)

    def exists(self):
        try:
            checked_file(self.db.lstat())
            return True
        except FileNotFoundError:
            return False

    def connect(self, mode):
        return sqlite3.connect(self.db.as_uri() + "?mode=" + mode, uri=True, timeout=10)

    def grant(self, user, registered, now, *, profile=None):
        """A receipt is newly signed only when the original account's membership proof verifies."""
        if not self.exists():
            return None
        with self.locked(), closing(self.connect("ro")) as db:
            owner = binding(self.secret, user)
            row = db.execute("SELECT m.registered,m.proof,c.freeze,c.issuer FROM members m CROSS JOIN cohort c "
                             "WHERE m.owner=? AND c.id=1", (owner,)).fetchone()
            if row is None:
                return None
            if type(registered) is not int:
                raise ValueError("The authenticated account registration timestamp is required")
            if row[0] != registered:
                return None
            key = signing_key(self.data)
            if pin(key) != row[3]:
                raise ValueError("Current private issuer differs from the cohort's Android release pin")
            key.public_key().verify(row[1], signed_record(row[2], owner, registered), ec.ECDSA(hashes.SHA256()))
            return ticket(key, profile or user, now + FREE_PERIOD, now)

    def remove(self, user):
        with self.locked():
            if self.exists():
                with closing(self.connect("rw")) as db, db:
                    db.execute("DELETE FROM members WHERE owner=?", (binding(self.secret, user),))

    def initialize(self, accounts, freeze, total, key):
        """Caller holds the directory lock and has checked each supplied account against the restored DB."""
        fd, tmp = tempfile.mkstemp(prefix=".grandfather-", dir=self.data)
        os.close(fd)
        try:
            with closing(sqlite3.connect(tmp)) as db, db:
                db.execute("CREATE TABLE cohort (id INTEGER PRIMARY KEY CHECK(id=1), freeze TEXT NOT NULL, "
                           "original_count INTEGER NOT NULL, issuer TEXT NOT NULL)")
                db.execute("CREATE TABLE members (owner TEXT PRIMARY KEY, registered INTEGER NOT NULL, proof BLOB NOT NULL)")
                db.execute("INSERT INTO cohort VALUES(1,?,?,?)", (freeze, total, pin(key)))
                for user, registered in accounts:
                    owner = binding(self.secret, user)
                    proof = key.sign(signed_record(freeze, owner, registered), ec.ECDSA(hashes.SHA256()))
                    db.execute("INSERT INTO members VALUES(?,?,?)", (owner, registered, proof))
            with open(tmp, "rb") as f:
                os.fsync(f.fileno())
            os.replace(tmp, self.db)
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)
