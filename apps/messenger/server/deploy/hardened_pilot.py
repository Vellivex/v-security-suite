# SPDX-License-Identifier: GPL-3.0-or-later
"""Initialize or verify lifetime free Hardened membership for one frozen account snapshot."""
import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys

from manage import Stack, locked, private_read
from vellivex_hardened_pilot import GrandfatheredAccounts, binding, checked_file, pin, signed_record, signing_key
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec


def snapshot(path, digest, count, domain):
    if not re.fullmatch(r"[0-9a-f]{64}", digest) or not 1 <= count <= 10000:
        raise ValueError("Supply the expected frozen file SHA-256 and account count")
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as src:
        checked_file(os.fstat(fd))
        raw = src.read(2_000_001)
    if len(raw) > 2_000_000 or hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("Frozen snapshot checksum differs")
    obj = json.loads(raw)
    if not isinstance(obj, dict) or set(obj) != {"accounts"} or not isinstance(obj["accounts"], list):
        raise ValueError("Unexpected snapshot format")
    users = []
    pattern = re.compile(r"@vx_[a-f0-9]{32}:" + re.escape(domain))
    for row in obj["accounts"]:
        if (not isinstance(row, dict) or set(row) != {"user_id", "creation_ts"} or
                not isinstance(row["user_id"], str) or not pattern.fullmatch(row["user_id"])
                or type(row["creation_ts"]) is not int or not 0 < row["creation_ts"] < 10**13):
            raise ValueError("Unexpected account identity or registration timestamp")
        users.append((row["user_id"], row["creation_ts"]))
    if len(users) != count or users != sorted(users) or len({u for u, _ in users}) != count:
        raise ValueError("Expected the exact sorted, unique frozen account snapshot")
    return users


def active_pairs(stack, frozen):
    # Input IDs were validated against the local generated MXID syntax; nothing personal appears in process arguments.
    quoted = ",".join("'" + user + "'" for user, _ in frozen)
    query = ("SELECT name,creation_ts FROM users WHERE name IN (" + quoted + ") AND deactivated=0 AND admin=0 "
             "AND is_guest=0 AND appservice_id IS NULL AND user_type IS NULL ORDER BY name;\n")
    result = stack.compose("exec", "-T", "database", "psql", "-U", "postgres", "-d", "messenger", "-XAtq",
                           "-v", "ON_ERROR_STOP=1", "-F", "|", input=query.encode(), stdout=subprocess.PIPE,
                           stderr=subprocess.PIPE)
    return {(user, int(created)) for user, created in
            (line.split("|") for line in result.stdout.decode("utf-8").splitlines())}


def membership(stack, frozen_file, digest, count, release_pin, action, recover_subset=False):
    frozen = snapshot(frozen_file, digest, count, stack.meta["domain"])
    data = stack.state / "synapse"
    secret = bytes.fromhex(private_read(data / "identity-secret"))
    if len(secret) != 32:
        raise ValueError("Invalid restored identity secret")
    store = GrandfatheredAccounts(data, secret)
    expected = release_pin.read_text(encoding="ascii").strip()
    with store.locked() as dirfd:
        key = signing_key(data)
        if pin(key) != expected:
            raise ValueError("Published Android public key and installed issuer differ")
        from vellivex_profile_state import verified_profiles
        identities = verified_profiles(data, secret)
        def current_pair(pair):
            user, registered = pair
            profile = identities.get(user[1:].split(":", 1)[0])
            if not profile:
                return pair
            original_ts, target, target_ts = profile
            if original_ts != registered:
                raise ValueError("Profile registration differs from the frozen membership")
            return ("@" + target + ":" + stack.meta["domain"], target_ts)
        lookup = [current_pair(pair) for pair in frozen]
        active = active_pairs(stack, lookup)
        with closing(sqlite3.connect((data / "email.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
            closed = {row[0] for row in db.execute("SELECT localpart FROM erasure_authorizations "
                                                   "WHERE state IN ('pending','complete')")}
        eligible = [original for original, live in zip(frozen, lookup)
                    if live in active and live[0][1:].split(":", 1)[0] not in closed]
        identities = {binding(secret, u): ts for u, ts in frozen}
        current = {binding(secret, u) for u, _ in eligible}
        if store.exists():
            with closing(store.connect("rw" if action == "grant-current" else "ro")) as db, db:
                row = db.execute("SELECT freeze,original_count,issuer FROM cohort WHERE id=1").fetchone()
                if row != (digest, count, expected):
                    raise ValueError("An existing fixed cohort differs; refusing replacement or widening")
                entries = db.execute("SELECT owner,registered,proof FROM members").fetchall()
                for owner, ts, proof in entries:
                    if identities.get(owner) != ts:
                        raise ValueError("Stored membership differs from the frozen identities")
                    key.public_key().verify(proof, signed_record(digest, owner, ts), ec.ECDSA(hashes.SHA256()))
                retained = {entry[0] for entry in entries} & current
                if action == "grant-current":
                    db.executemany("DELETE FROM members WHERE owner=?", [(owner,) for owner, _, _ in entries if owner not in current])
                return len(retained)
        if len(eligible) != count and not recover_subset:
            raise ValueError("A frozen account has closed, changed or is absent from the restored database")
        if action == "grant-current":
            store.initialize(eligible, digest, count, key)
            os.fsync(dirfd)
        return len(eligible)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("action", choices=("check-current","grant-current"))
    parser.add_argument("--snapshot-json", type=Path, required=True)
    parser.add_argument("--snapshot-sha256", required=True)
    parser.add_argument("--expected-count", type=int, required=True)
    parser.add_argument("--public-key", type=Path, required=True)
    parser.add_argument("--recover-available-subset", action="store_true",
                        help="Recover only still-active matching accounts when restoring an older snapshot")
    args = parser.parse_args()
    os.umask(0o077)
    stack = Stack(args.state_dir.absolute())
    with locked(stack.state):
        number = membership(stack, args.snapshot_json, args.snapshot_sha256, args.expected_count, args.public_key,
                            args.action, args.recover_available_subset)
    print(f"Verified {number} eligible account(s) from the frozen cohort of {args.expected_count}.",
          "Membership stored." if args.action == "grant-current" else "Read-only check completed.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Never log raw account records, signed receipts, or query bodies.
        print("Cohort operation stopped.", str(error) if type(error) == ValueError and "line" not in str(error)
              else "Check the frozen input, published issuer, protected data or deployment database.", file=sys.stderr)
        sys.exit(1)
