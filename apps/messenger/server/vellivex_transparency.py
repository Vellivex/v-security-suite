# SPDX-License-Identifier: GPL-3.0-or-later
"""Opt-in append-only log of master key commitments for opaque local accounts.

Each client replays every leaf. This is deliberately bounded to a small service.
Public endpoints never accept an account selector or a client-supplied key.
"""
import base64
import hashlib
import os
from pathlib import Path
import re
import sqlite3
import stat
import time
from contextlib import contextmanager

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

MAX_LEAVES = 1024
MAX_CHANGES = 32
LEAF_SIZE = 65
ZERO = bytes(32)
MAX_NOTE = 32 * 1024
MAX_AGE = 86400
SKEW = 300
SERVER = "messenger.vellivex.com"
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:/-]{0,199}")
USER = re.compile(r"@vx_[0-9a-f]{32}")
MAX_RESPONSE = 128 * 1024


def require(ok):
    if not ok:
        raise ValueError("Invalid transparency data")


def sha(data):
    return hashlib.sha256(data).digest()


def b64(data):
    return base64.b64encode(data).decode("ascii")


def decode(value, length=None):
    require(type(value) is str)
    raw = base64.b64decode(value, validate=True)
    require(b64(raw) == value and (length is None or len(raw) == length))
    return raw


def origin(server):
    # Allow loopback integration fixtures only by using a reserved .test domain.
    require(server == SERVER or re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,70}\.test", server))
    return server + "/keys/v1"


def tag_for(user, server):
    origin(server)
    require(type(user) is str and USER.fullmatch(user.split(":")[0]) and user.endswith(":" + server)
            and user.count(":") == 1)
    return sha(b"Vellivex/Account/v1\0" + user.encode("ascii"))


def master_for(user, reply):
    require(type(reply) is dict and type(reply.get("failures", {})) is dict and not reply.get("failures"))
    masters = reply.get("master_keys")
    require(type(masters) is dict and set(masters) == {user})
    master = masters[user]
    require(type(master) is dict and master.get("user_id") == user and master.get("usage") == ["master"])
    keys = master.get("keys")
    require(type(keys) is dict and len(keys) == 1)
    name, encoded = next(iter(keys.items()))
    require(type(encoded) is str and len(encoded) in (43, 44))
    raw = decode(encoded + ("=" if len(encoded) == 43 else ""), 32)
    require(raw != ZERO and name == "ed25519:" + b64(raw).rstrip("="))
    return raw


def commitment(tag, key):
    require(len(tag) == 32 and len(key) == 32 and key != ZERO)
    return sha(b"Vellivex/Master/v1\0" + tag + key)


def split(n):
    require(n > 1)
    return 1 << ((n - 1).bit_length() - 1)


def tree(leaves):
    """RFC 6962 section 2.1. A leaf is its exact 65-byte binary encoding."""
    if not leaves:
        return sha(b"")
    if len(leaves) == 1:
        return sha(b"\x00" + leaves[0])
    k = split(len(leaves))
    return sha(b"\x01" + tree(leaves[:k]) + tree(leaves[k:]))


def consistency(leaves, old):
    """RFC 6962 section 2.1.2. Generate the path from an earlier tree size."""
    require(type(old) is int and 0 <= old <= len(leaves) <= MAX_LEAVES)

    def path(values, m, complete):
        if len(values) == m:
            return [] if complete else [tree(values)]
        k = split(len(values))
        if m <= k:
            return path(values[:k], m, complete) + [tree(values[k:])]
        return path(values[k:], m - k, False) + [tree(values[:k])]

    return [] if old == 0 else path(leaves, old, True)


def replay(leaves):
    latest, counts = {}, {}
    require(len(leaves) <= MAX_LEAVES)
    for leaf in leaves:
        require(type(leaf) is bytes and len(leaf) == LEAF_SIZE)
        kind, tag, value = leaf[0], leaf[1:33], leaf[33:]
        require(tag != ZERO)
        current = latest.get(tag, ZERO)
        require((kind == 1 and value != ZERO and value != current) or
                (kind == 2 and value == ZERO and current != ZERO))
        counts[tag] = counts.get(tag, 0) + 1
        require(counts[tag] + int(kind == 1) <= MAX_CHANGES)
        latest[tag] = value
    require(len(leaves) + sum(v != ZERO for v in latest.values()) <= MAX_LEAVES)
    return latest, counts


def public(private):
    return private.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)


def key_id(name, kind, raw):
    require(NAME.fullmatch(name) and kind in (1, 4) and len(raw) == 32 and raw != ZERO)
    return sha(name.encode("ascii") + b"\n" + bytes([kind]) + raw)[:4]


def vkey(name, kind, raw):
    return f"{name}+{key_id(name, kind, raw).hex()}+{b64(bytes([kind]) + raw)}"


def parse_key(text, kind):
    require(type(text) is str and len(text) <= 300)
    name, _, material = text.split("+", 2)
    raw = decode(material, 33)[1:]
    require(text == vkey(name, kind, raw))
    return name, raw


def body(name, leaves):
    require(NAME.fullmatch(name) and len(leaves) <= MAX_LEAVES)
    return f"{name}\n{len(leaves)}\n{b64(tree(leaves))}\n"


def line(name, kind, raw, signature):
    return f"— {name} {b64(key_id(name, kind, raw) + signature)}\n"


def sign_note(name, private, leaves):
    text = body(name, leaves)
    return text + "\n" + line(name, 1, public(private), private.sign(text.encode("ascii")))


def sign_witness(name, private, text, timestamp):
    msg = f"cosignature/v1\ntime {timestamp}\n{text}".encode("ascii")
    return line(name, 4, public(private), timestamp.to_bytes(8, "big") + private.sign(msg))


def verify_note(note, operator, leaves, witness=None, now=None, historical=False):
    """C2SP tlog-checkpoint. Verify the matching prefix and every known signature."""
    require(type(note) is str and len(note.encode("utf8")) <= MAX_NOTE and note.endswith("\n"))
    name, raw = parse_key(operator, 1)
    first, number, digest, space, signatures = note.split("\n", 4)
    require(first == name and space == "" and re.fullmatch("0|[1-9][0-9]{0,3}", number))
    size = int(number)
    require(size <= len(leaves) and (historical or size == len(leaves)))
    text = body(name, leaves[:size])
    require(digest == text.split("\n")[2])
    pinned = {(name, key_id(name, 1, raw)): (1, raw)}
    if witness is not None:
        wname, wraw = parse_key(witness, 4)
        require(wname != name and wraw != raw)
        pinned[(wname, key_id(wname, 4, wraw))] = (4, wraw)
    lines = signatures[:-1].split("\n")
    require(1 <= len(lines) <= 32)
    seen = set()
    stamp = None
    for entry in lines:
        mark, key, encoded = entry.split(" ")
        require(mark == "—" and NAME.fullmatch(key))
        payload = decode(encoded)
        require(len(payload) > 4)
        pair = (key, payload[:4])
        if pair not in pinned:
            continue
        kind, signer = pinned[pair]
        require(kind not in seen)
        seen.add(kind)
        before = ""
        if kind == 4:
            require(len(payload) == 76)
            stamp = int.from_bytes(payload[4:12], "big")
            require(0 < stamp < (1 << 63))
            before = f"cosignature/v1\ntime {stamp}\n"
        else:
            require(len(payload) == 68)
        try:
            Ed25519PublicKey.from_public_bytes(signer).verify(payload[-64:], (before + text).encode("ascii"))
        except InvalidSignature:
            raise ValueError("Invalid transparency signature") from None
    require(1 in seen)
    if witness is not None:
        require(stamp is not None)
        if not historical:
            clock = int(time.time()) if now is None else now
            require(clock - MAX_AGE <= stamp <= clock + SKEW)
    return stamp


def unpack(response, operator, witness=None):
    require(type(response) is dict and set(response) == {"checkpoint", "leaves"})
    require(type(response["leaves"]) is str and len(response["leaves"]) <= MAX_RESPONSE)
    joined = decode(response["leaves"])
    require(len(joined) % LEAF_SIZE == 0 and len(joined) <= MAX_LEAVES * LEAF_SIZE)
    leaves = [joined[i:i + LEAF_SIZE] for i in range(0, len(joined), LEAF_SIZE)]
    replay(leaves)
    verify_note(response["checkpoint"], operator, leaves, witness)
    return leaves


def private_path(path, directory=False):
    p = Path(path)
    info = p.lstat()
    require(p.is_absolute() and p.resolve() == p and info.st_uid == os.geteuid() and not info.st_mode & 0o077)
    require(stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode) and info.st_nlink == 1)
    return p


def create(path, data):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as out:
        out.write(data)
        out.flush()
        os.fsync(out.fileno())
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def new_key(path):
    private = Ed25519PrivateKey.generate()
    create(path, private.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                                       serialization.NoEncryption()))
    return private


def load_key(path):
    raw = private_path(path).read_bytes()
    require(len(raw) == 32 and raw != ZERO)
    return Ed25519PrivateKey.from_private_bytes(raw)


@contextmanager
def transaction(path, write=False):
    db = sqlite3.connect(private_path(path).as_uri() + "?mode=rw", uri=True, timeout=3, isolation_level=None)
    try:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA synchronous=FULL")
        db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        yield db
        db.commit()
    finally:
        db.close()


class Directory:
    @staticmethod
    def init(state_dir, server_name):
        name = origin(server_name)
        root = private_path(state_dir, True) / "transparency"
        root.mkdir(mode=0o700)
        private = new_key(root / "operator.key")
        pin = vkey(name, 1, public(private))
        path = root / "log.db"
        create(path, b"")
        with transaction(path, True) as db:
            db.execute("CREATE TABLE history (position INTEGER PRIMARY KEY, leaf BLOB NOT NULL)")
            db.execute("CREATE TABLE state (version INTEGER PRIMARY KEY, pin TEXT NOT NULL, "
                       "note TEXT NOT NULL, witnessed TEXT, last_try INTEGER NOT NULL, "
                       "prior_size INTEGER NOT NULL)")
            db.execute("INSERT INTO state VALUES (1, ?, ?, NULL, 0, 0)", (pin, sign_note(name, private, [])))
        return pin

    def __init__(self, state_dir, server_name):
        self.name = origin(server_name)
        self.server = server_name
        self.folder = private_path(private_path(state_dir, True) / "transparency", True)
        self.private = load_key(self.folder / "operator.key")
        self.pin = vkey(self.name, 1, public(self.private))
        self.path = self.folder / "log.db"
        self.witness = os.environ.get("VELLIVEX_KT_WITNESS") or None
        if self.witness:
            name, raw = parse_key(self.witness, 4)
            require(name != self.name and raw != public(self.private))
        self.snapshot()

    def _read(self, db):
        meta, = db.execute("SELECT version, pin, note, witnessed FROM state").fetchall()
        version, pin, note, witnessed = meta
        require(version == 1 and pin == self.pin)
        rows = db.execute("SELECT position, leaf FROM history ORDER BY position LIMIT ?", (MAX_LEAVES + 1,)).fetchall()
        require(all(index == i + 1 for i, (index, _) in enumerate(rows)))
        leaves = [row[1] for row in rows]
        replay(leaves)
        verify_note(note, self.pin, leaves)
        if self.witness and witnessed:
            verify_note(witnessed, self.pin, leaves, self.witness, historical=True)
            require(witnessed.startswith(note))
        return leaves, note, witnessed

    def _response(self, leaves, note, witnessed):
        return {"checkpoint": witnessed if self.witness and witnessed else note, "leaves": b64(b"".join(leaves))}

    def snapshot(self):
        with transaction(self.path) as db:
            return self._response(*self._read(db))

    def execute(self, operation, user_id, device_id, key_query):
        if operation == "log":
            require(user_id is None and device_id is None and key_query is None)
            return 200, self.snapshot()
        require(operation in ("publish", "revoke") and type(device_id) is str and 0 < len(device_id) <= 256)
        tag = tag_for(user_id, self.server)
        # Preserve ordering across an in-flight Matrix query and concurrent withdrawals.
        with transaction(self.path) as db:
            before = self._read(db)[1]
        expected = ZERO
        if operation == "publish":
            if not callable(key_query):
                return 503, {}
            try:
                expected = commitment(tag, master_for(user_id, key_query()))
            except (ValueError, TypeError):
                return 409, {}
        with transaction(self.path, True) as db:
            leaves, note, witnessed = self._read(db)
            latest, counts = replay(leaves)
            if note != before:
                return 409, {}
            if latest.get(tag) == expected:
                return 200, self._response(leaves, note, witnessed)
            if expected == ZERO and tag not in latest:
                return 409, {}
            # Preserve space for one withdrawal per currently active tag.
            active = sum(value != ZERO for value in latest.values())
            if expected != ZERO and (counts.get(tag, 0) + 2 > MAX_CHANGES or
                                     len(leaves) + 1 + active + int(latest.get(tag, ZERO) == ZERO) > MAX_LEAVES):
                return 429, {}
            leaf = (b"\x01" if expected != ZERO else b"\x02") + tag + expected
            leaves.append(leaf)
            replay(leaves)
            note = sign_note(self.name, self.private, leaves)
            db.execute("INSERT INTO history VALUES (?, ?)", (len(leaves), leaf))
            db.execute("UPDATE state SET note=?, witnessed=NULL WHERE version=1", (note,))
            return 200, self._response(leaves, note, None)


def self_test():
    """No public endpoint, persistent host directory, Matrix account or credential needed."""
    import tempfile
    from unittest.mock import patch

    server = "isolated.test"
    uid = "@vx_" + "1" * 32 + ":" + server
    with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"VELLIVEX_KT_WITNESS": ""}):
        root = Path(tmp).resolve()
        pin = Directory.init(root, server)
        current = Directory(root, server)
        require(pin == current.pin and not unpack(current.snapshot(), pin))
        value = public(Ed25519PrivateKey.generate())
        raw = b64(value).rstrip("=")

        def query():
            return {"master_keys": {uid: {"user_id": uid, "usage": ["master"], "keys": {"ed25519:" + raw: raw}}}}

        code, result = current.execute("publish", uid, "test", query)
        require(code == 200 and result == Directory(root, server).snapshot())
        first = unpack(result, pin)
        require(len(first) == 1 and replay(first)[0][tag_for(uid, server)] == commitment(tag_for(uid, server), value))
        code, result = current.execute("revoke", uid, "test", None)
        require(code == 200)
        second = unpack(result, pin)
        require(len(second) == 2 and first == second[:1] and replay(second)[0][tag_for(uid, server)] == ZERO)
    require(not root.exists())


def main():
    import argparse

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("init", "inspect", "self-test"))
    parser.add_argument("state_dir", nargs="?", type=Path)
    parser.add_argument("--server-name", default=SERVER)
    args = parser.parse_args()
    if args.action == "self-test":
        require(args.state_dir is None)
        self_test()
        print("PASS temporary initialization, publish, reload, proof and withdrawal")
        return
    require(args.state_dir is not None)
    if args.action == "init":
        print(Directory.init(args.state_dir, args.server_name))
    else:
        directory = Directory(args.state_dir, args.server_name)
        print(directory.pin)
        print(directory.snapshot()["checkpoint"], end="")


if __name__ == "__main__":
    main()
