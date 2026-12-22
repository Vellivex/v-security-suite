# SPDX-License-Identifier: GPL-3.0-or-later
"""Exact-match contact handles in the broker's private SQLite database."""

import base64
from contextlib import closing
import hmac
import re
import secrets

LOCALPART = re.compile(r"vx_[0-9a-f]{32}")
USERNAME = re.compile(r"[A-Za-z][A-Za-z0-9_]{2,31}")
LINK = re.compile(r"[A-Za-z0-9_-]{43}")
RESERVED = {"admin", "administrator", "moderator", "support", "security", "system", "vellivex"}
MAX_REVISION = (1 << 53) - 1  # interoperable JSON integer


class ContactClosed(Exception):
    pass


class ContactChanged(Exception):
    pass


class NameUnavailable(Exception):
    pass


class ContactLimit(Exception):
    pass


def username(value):
    # Validate before folding. Unicode lookalikes, full IDs and partial matches are not handles.
    if not isinstance(value, str) or not USERNAME.fullmatch(value) or value.lower().startswith("vx_"):
        raise ValueError("Invalid username")
    return value.lower()


def link_bytes(value):
    if not isinstance(value, str) or not LINK.fullmatch(value):
        raise ValueError("Invalid contact link")
    raw = base64.urlsafe_b64decode(value + "=")
    if base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii") != value:
        raise ValueError("Invalid contact link")
    return raw


def reserved(name):
    return name in RESERVED or name.startswith("vellivex_")


def valid_owner(owner):
    return isinstance(owner, str) and LOCALPART.fullmatch(owner) is not None


class ContactBook:
    def __init__(self, state):
        self.state = state

    @staticmethod
    def install(db):
        db.execute("""CREATE TABLE IF NOT EXISTS contact_profiles (
            owner TEXT PRIMARY KEY, username TEXT UNIQUE COLLATE NOCASE,
            link_digest BLOB UNIQUE, revision INTEGER NOT NULL CHECK(revision>0))""")
        # A previously shared username cannot later direct someone to a different account.
        # Only active usernames have a readable spelling. Closure severs the owner mapping.
        db.execute("""CREATE TABLE IF NOT EXISTS contact_claims (
            tag BLOB PRIMARY KEY, owner TEXT, created_at INTEGER NOT NULL) WITHOUT ROWID""")
        db.execute("CREATE INDEX IF NOT EXISTS contact_owners ON contact_claims(owner, created_at)")
        # Cover direct closure, an armed emergency request and offline receipt import,
        # including closures written by an older broker after a software rollback.
        for label, event in (("insert", "INSERT"), ("update", "UPDATE OF state")):
            db.execute(f"""CREATE TRIGGER IF NOT EXISTS contact_closure_{label}
                AFTER {event} ON erasure_authorizations WHEN NEW.state IN ('pending','complete')
                BEGIN
                    DELETE FROM contact_profiles WHERE owner=NEW.localpart;
                    UPDATE contact_claims SET owner=NULL, created_at=0 WHERE owner=NEW.localpart;
                END""")

    def _owner(self, db, owner):
        if not valid_owner(owner) or self.state._closed(db, owner):
            raise ContactClosed

    def _name_tag(self, name):
        # Bind reservations to the stable deployment identity across disaster recovery.
        return hmac.digest(self.state.identity_secret, b"contact-username-v1\0" + name.encode("ascii"), "sha256")

    def _token_tag(self, token):
        return self.state._digest("contact-link-v1", link_bytes(token))

    @staticmethod
    def _profile(db, owner):
        row = db.execute("SELECT username, link_digest IS NOT NULL, revision FROM contact_profiles WHERE owner=?",
                         (owner,)).fetchone()
        name, active, revision = row or (None, False, 0)
        return {"username": name, "link_active": bool(active), "revision": revision}

    def read(self, owner):
        with closing(self.state._connect()) as db, db:
            db.execute("BEGIN")
            self._owner(db, owner)
            return self._profile(db, owner)

    def _claim(self, db, owner, name):
        if reserved(name):
            raise NameUnavailable
        tag = self._name_tag(name)
        claim = db.execute("SELECT owner FROM contact_claims WHERE tag=?", (tag,)).fetchone()
        if claim:
            if claim[0] != owner:
                raise NameUnavailable
            return
        now = int(self.state.now())
        # Bound bulk reservation across devices and process restarts. Previously held names,
        # removing a name and revoking a link do not consume new reservations.
        if db.execute("SELECT COUNT(*) FROM contact_claims WHERE owner=? AND created_at>?",
                      (owner, now - 86400)).fetchone()[0] >= 10:
            raise ContactLimit
        db.execute("INSERT INTO contact_claims VALUES(?,?,?)", (tag, owner, now))

    def change(self, owner, revision, operation, value):
        if type(revision) is not int or not 0 <= revision < MAX_REVISION:
            raise ValueError("Invalid contact revision")
        if operation == "username":
            value = username(value) if value is not None else None
        elif operation != "link" or value not in ("reset", "revoke"):
            raise ValueError("Invalid contact change")
        with closing(self.state._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            self._owner(db, owner)
            prior = self._profile(db, owner)
            if prior["revision"] != revision:
                raise ContactChanged
            token = None
            if operation == "username":
                if value is not None:
                    self._claim(db, owner, value)
                db.execute("""INSERT INTO contact_profiles(owner, username, revision) VALUES(?,?,?)
                    ON CONFLICT(owner) DO UPDATE SET username=excluded.username, revision=excluded.revision""",
                           (owner, value, revision + 1))
            else:
                digest = None
                if value == "reset":
                    token = secrets.token_urlsafe(32)
                    digest = self._token_tag(token)
                    if db.execute("SELECT 1 FROM contact_profiles WHERE link_digest=?", (digest,)).fetchone():
                        raise ContactLimit
                db.execute("""INSERT INTO contact_profiles(owner, link_digest, revision) VALUES(?,?,?)
                    ON CONFLICT(owner) DO UPDATE SET link_digest=excluded.link_digest, revision=excluded.revision""",
                           (owner, digest, revision + 1))
            result = self._profile(db, owner)
            if token is not None:
                result["token"] = token
            return result

    def deactivate(self, owner):
        # Native Matrix deactivation can be reversed by an administrator. A later
        # reactivation must still require fresh consent before making a handle live.
        if not valid_owner(owner):
            return
        with closing(self.state._connect()) as db, db:
            db.execute("""UPDATE contact_profiles SET username=NULL, link_digest=NULL, revision=revision+1
                          WHERE owner=? AND (username IS NOT NULL OR link_digest IS NOT NULL)""", (owner,))

    def resolve(self, owner, field, value):
        if field == "username":
            query, key = "SELECT owner FROM contact_profiles WHERE username=?", username(value)
        elif field == "token":
            query, key = "SELECT owner FROM contact_profiles WHERE link_digest=?", self._token_tag(value)
        else:
            raise ValueError("Invalid contact lookup")
        with closing(self.state._connect()) as db, db:
            db.execute("BEGIN")
            self._owner(db, owner)
            found = db.execute(query, (key,)).fetchone()
            if not found or not valid_owner(found[0]) or self.state._closed(db, found[0]):
                return None
            return found[0]

    def export_names(self):
        """For the encrypted offline backup only. Never include a link or link digest."""
        with closing(self.state._connect()) as db, db:
            db.execute("BEGIN")
            profiles = [list(r) for r in db.execute(
                "SELECT owner, username, revision FROM contact_profiles ORDER BY owner")]
            claims = [[tag.hex(), owner] for tag, owner in db.execute(
                "SELECT tag, owner FROM contact_claims ORDER BY tag")]
            return {"profiles": profiles, "claims": claims}

    def _validate(self, ledger):
        if (type(ledger) is not dict or set(ledger) != {"profiles", "claims"}
                or not all(isinstance(value, list) for value in ledger.values())):
            raise ValueError("Invalid contact snapshot")
        profiles, claims = {}, {}
        for row in ledger["profiles"]:
            if not isinstance(row, list) or len(row) != 3:
                raise ValueError("Invalid contact profile")
            owner, name, revision = row
            if (not valid_owner(owner) or owner in profiles or type(revision) is not int
                    or not 1 <= revision < MAX_REVISION or
                    (name is not None and (username(name) != name or reserved(name)))):
                raise ValueError("Invalid contact profile")
            profiles[owner] = (name, revision)
        for row in ledger["claims"]:
            if not isinstance(row, list) or len(row) != 2:
                raise ValueError("Invalid contact reservation")
            tag, owner = row
            if (not isinstance(tag, str) or not re.fullmatch(r"[0-9a-f]{64}", tag) or tag in claims
                    or (owner is not None and (not valid_owner(owner) or owner not in profiles))):
                raise ValueError("Invalid contact reservation")
            claims[tag] = owner
        for owner, (name, _) in profiles.items():
            if name is not None and claims.get(self._name_tag(name).hex()) != owner:
                raise ValueError("Missing contact reservation")
        return profiles, claims

    def restore_names(self, current, previous):
        """Restore the newest trusted ledger only. Refuse rollbacks or reassignment."""
        profiles, claims = self._validate(current)
        old_profiles, old_claims = self._validate(previous)
        with closing(self.state._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if (db.execute("SELECT 1 FROM contact_profiles LIMIT 1").fetchone()
                    or db.execute("SELECT 1 FROM contact_claims LIMIT 1").fetchone()):
                raise ValueError("Contact restore requires an empty directory")
            for owner, (name, revision) in old_profiles.items():
                if self.state._closed(db, owner):
                    continue
                newer = profiles.get(owner)
                if not newer or newer[1] < revision or (newer[1] == revision and newer[0] != name):
                    raise ValueError("Missing or conflicting contact change")
            for tag, owner in old_claims.items():
                if tag not in claims or (claims[tag] != owner and not (
                        claims[tag] is None and owner and self.state._closed(db, owner))):
                    raise ValueError("Missing or reassigned contact reservation")
            for owner, (name, revision) in profiles.items():
                if self.state._closed(db, owner):
                    raise ValueError("Cannot restore a closed contact")
                # Invalidate any pre-restore edit and require fresh consent for a new link.
                db.execute("INSERT INTO contact_profiles(owner,username,revision) VALUES(?,?,?)",
                           (owner, name, revision + 1))
            db.executemany("INSERT INTO contact_claims(tag,owner,created_at) VALUES(?,?,0)",
                           ((bytes.fromhex(tag), owner) for tag, owner in claims.items()))
