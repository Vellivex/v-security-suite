# SPDX-License-Identifier: GPL-3.0-or-later
"""Independent log replay or explicit C2SP witness submission. Never run a witness on the log host."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import sys
import time
from urllib.parse import urlsplit

from vellivex_transparency import (
    Directory, MAX_NOTE, MAX_RESPONSE, SERVER, b64, body, consistency, create,
    decode, key_id, load_key, new_key, parse_key, private_path, public, require,
    sign_witness, transaction, unpack, verify_note, vkey,
)


def unique(fields):
    require(len(fields) == len(dict(fields)))
    return dict(fields)


def init_watch(root, operator, witness):
    """Pin two public keys once, without creating or loading a signing key."""
    service, log_raw = parse_key(operator, 1)
    name, raw = parse_key(witness, 4)
    require(name != service and raw != log_raw)
    folder = private_path(root, True)
    require(not any(folder.iterdir()))
    path = folder / "watch.db"
    create(path, b"")
    with transaction(path, True) as db:
        db.execute("CREATE TABLE watch (operator TEXT, witness TEXT, note TEXT, checked INTEGER)")
        db.execute("INSERT INTO watch VALUES (?, ?, NULL, 0)", (operator, witness))


def check_published(root, response, now=None):
    """Verify what the service actually supplied, against a persistent witnessed prefix."""
    path = private_path(root, True) / "watch.db"
    with transaction(path, True) as db:
        (operator, witness, prior, checked), = db.execute(
            "SELECT operator, witness, note, checked FROM watch").fetchall()
        now = int(time.time()) if now is None else now
        require(0 < now < (1 << 63) and now >= checked)
        leaves = unpack(response, operator)
        require(leaves)
        stamp = verify_note(response["checkpoint"], operator, leaves, witness, now)
        if prior is None:
            require(checked == 0)
        else:
            require(checked > 0)
            previous = verify_note(prior, operator, leaves, witness, historical=True)
            require(stamp >= previous)
        # Store only the verified checkpoint and pinned signatures. Unrelated
        # signatures and linkable account commitments must never reach SQLite.
        text = body(parse_key(operator, 1)[0], leaves)
        sigs = response["checkpoint"][len(text) + 1:]
        note = text + "\n" + recognized(sigs, operator, 1) + recognized(sigs, witness, 4)
        db.execute("UPDATE watch SET note=?, checked=?", (note, now))
    return len(leaves), stamp


def init_monitor(root, operator, name, *, peer=None):
    service, log_key = parse_key(operator, 1)
    require(name != service)
    if peer is not None:
        peer_name, peer_raw = parse_key(peer, 4)
        require(peer_name not in (service, name) and peer_raw != log_key)
    folder = private_path(root, True)
    require(not (folder / "transparency").exists())
    monitor = folder / "monitor"
    monitor.mkdir(mode=0o700)
    private = new_key(monitor / "witness.key")
    require(public(private) != log_key)
    pin = vkey(name, 4, public(private))
    path = monitor / "monitor.db"
    create(path, b"")
    with transaction(path, True) as db:
        if peer is None:
            db.execute("CREATE TABLE view (operator TEXT, witness TEXT, note TEXT, stamp INTEGER)")
            db.execute("INSERT INTO view VALUES (?, ?, NULL, 0)", (operator, pin))
        else:
            # A legacy monitor must fail closed on this state, never issue an unpaired signature.
            require(peer_raw != public(private))
            db.execute("CREATE TABLE paired_view (operator TEXT, witness TEXT, note TEXT, stamp INTEGER, peer TEXT)")
            db.execute("INSERT INTO paired_view VALUES (?, ?, NULL, 0, ?)", (operator, pin, peer))
    return pin


def peer_note(response, operator, peer, receipt, now=None):
    """Match a separate monitor's public receipt to our own nonempty, fully verified snapshot."""
    leaves = unpack(response, operator)
    require(leaves and recognized(receipt, peer, 4) == receipt)
    text = body(parse_key(operator, 1)[0], leaves)
    log_line = recognized(response["checkpoint"][len(text) + 1:], operator, 1)
    # Only the supplied, separately pinned receipt counts. Ignore signatures bundled by the host.
    stamp = verify_note(text + "\n" + log_line + receipt, operator, leaves, peer, now)
    return leaves, stamp


def observe(root, response, now=None, *, peer_receipt=None):
    """Separate operator. Recompute the entire log, verify the saved prefix, commit before release."""
    folder = private_path(private_path(root, True) / "monitor", True)
    private = load_key(folder / "witness.key")
    with transaction(folder / "monitor.db", True) as db:
        (table,), = db.execute("SELECT name FROM sqlite_master WHERE type='table' "
                               "AND name IN ('view','paired_view')").fetchall()
        if table == "paired_view":
            row, = db.execute("SELECT operator, witness, note, stamp, peer FROM paired_view").fetchall()
            operator, witness, prior, stamp, peer = row
            require(peer is not None and peer_receipt is not None)
        else:
            require(peer_receipt is None)
            row, = db.execute("SELECT operator, witness, note, stamp FROM view").fetchall()
            operator, witness, prior, stamp = row
            peer = None
        service, log_key = parse_key(operator, 1)
        name, raw = parse_key(witness, 4)
        require(public(private) == raw and raw != log_key and name != service)
        now = int(time.time()) if now is None else now
        if peer is None:
            leaves = unpack(response, operator)
        else:
            peer_name, peer_raw = parse_key(peer, 4)
            require(peer_name != name and peer_raw != raw)
            leaves, peer_time = peer_note(response, operator, peer, peer_receipt, now)
        require(0 < now < (1 << 63) and now >= stamp)
        if prior is None:
            require(stamp == 0)
        else:
            require(verify_note(prior, operator, leaves, witness, historical=True) == stamp)
            if peer is not None:
                require(verify_note(prior, operator, leaves, peer, historical=True) <= peer_time)
        # Remove any previous witness lines. Retain only the verified log signature.
        text = body(service, leaves)
        log_line = recognized(response["checkpoint"][len(text) + 1:], operator, 1)
        endorsement = sign_witness(name, private, text, now)
        note = text + "\n" + log_line + endorsement
        require(verify_note(note, operator, leaves, witness, now) == now)
        if peer is None:
            db.execute("UPDATE view SET note=?, stamp=?", (note, now))
        else:
            db.execute("UPDATE paired_view SET note=?, stamp=?", (note + peer_receipt, now))
    return endorsement


def recognized(sigs, pin, kind):
    """Select exactly one matching signature, allowing other C2SP signatures in the response."""
    name, raw = parse_key(pin, kind)
    identity = key_id(name, kind, raw)
    require(type(sigs) is str and len(sigs.encode()) <= MAX_NOTE and sigs.endswith("\n"))
    lines = sigs[:-1].split("\n")
    require(1 <= len(lines) <= 32)
    selected = []
    for line in lines:
        marker, label, data = line.split(" ")
        require(marker == "—" and label and "+" not in label and not any(c.isspace() or ord(c) < 32 for c in label))
        sig = decode(data)
        require(len(sig) > 4)
        if label == name and sig[:4] == identity:
            selected.append(line + "\n")
    require(len(selected) == 1)
    return selected[0]


def attach(directory, signatures, now=None):
    """Only publish a valid fresh cosignature on the current signed tree."""
    require(directory.witness)
    sig = recognized(signatures, directory.witness, 4)
    with transaction(directory.path, True) as db:
        leaves, note, existing = directory._read(db)
        result = note + sig
        stamp = verify_note(result, directory.pin, leaves, directory.witness, now)
        if existing:
            previous = verify_note(existing, directory.pin, leaves, directory.witness, historical=True)
            require(stamp >= previous)
        db.execute("UPDATE state SET witnessed=?, prior_size=? WHERE version=1", (result, len(leaves)))
    return len(leaves)


def request(old, leaves, note):
    require(len(note.encode("utf-8")) <= MAX_NOTE)
    path = [b64(item) for item in consistency(leaves, old)]
    require(len(path) <= 63)
    lines = [f"old {old}", *path, "", note]
    return "\n".join(lines).encode("utf-8")


def address(endpoint):
    require(type(endpoint) is str and endpoint.isascii() and len(endpoint) <= 512)
    parsed = urlsplit(endpoint)
    require(parsed.scheme == "https" and parsed.netloc == parsed.hostname and parsed.hostname and
            re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,249}\.[a-z]{2,30}", parsed.hostname) and
            re.fullmatch(r"/(?:[A-Za-z0-9._~-]+/)*add-checkpoint", parsed.path) and
            not any(piece in (".", "..") for piece in parsed.path.split("/")) and
            endpoint == f"https://{parsed.hostname}{parsed.path}")
    return parsed.hostname, parsed.path


def submit_http(endpoint, data):
    # The administrator pins the submission URL. No environment proxies, redirects, bearer or cookies.
    host, path = address(endpoint)
    conn = http.client.HTTPSConnection(host, timeout=8, context=ssl.create_default_context())
    try:
        conn.request("POST", path, body=data, headers={
            "Content-Type": "text/plain; charset=utf-8",
            "User-Agent": "Vellivex-Key-Log/1",
            "Cache-Control": "no-store",
        })
        response = conn.getresponse()
        content = response.read(MAX_NOTE + 1)
        require(len(content) <= MAX_NOTE)
        return response.status, response.getheader("Content-Type", ""), content
    finally:
        conn.close()


def submit(directory, endpoint, *, post=submit_http, now=None):
    """An explicit operator action. Never invoked by publish, log, revoke, startup or the app."""
    require(directory.witness)
    address(endpoint)
    now = int(time.time()) if now is None else now
    with transaction(directory.path, True) as db:
        leaves, note, _ = directory._read(db)
        last_try, old = db.execute("SELECT last_try, prior_size FROM state WHERE version=1").fetchone()
        require(type(last_try) is int and 0 <= last_try <= now - 3600)
        require(0 <= old <= len(leaves))
        db.execute("UPDATE state SET last_try=? WHERE version=1", (now,))
    # At most one resynchronization attempt. Do not commit or reveal the leaf list.
    for attempt in (0, 1):
        status, content_type, payload = post(endpoint, request(old, leaves, note))
        require(type(payload) is bytes and 0 < len(payload) <= MAX_NOTE)
        if status == 200:
            return attach(directory, payload.decode("utf-8"), now)
        require(attempt == 0 and status == 409 and
                content_type.split(";")[0].strip().lower() == "text/x.tlog.size" and
                re.fullmatch(rb"(0|[1-9][0-9]{0,3})\n", payload))
        current = int(payload)
        require(0 <= current <= len(leaves) and current != old)
        old = current
    raise ValueError("Inconsistent witness")


def read_stdin():
    data = sys.stdin.buffer.read(MAX_RESPONSE + 1)
    require(0 < len(data) <= MAX_RESPONSE)
    return data.decode("utf-8")


def read_receipt(path):
    with path.open("rb") as src:
        receipt = src.read(MAX_NOTE + 1)
    require(0 < len(receipt) <= MAX_NOTE)
    return receipt.decode("utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    check = sub.add_parser("verify-peer", help="Read-only comparison, no local private key or stored history")
    check.add_argument("--operator", required=True)
    check.add_argument("--peer-key", required=True)
    check.add_argument("--peer-receipt", type=Path, required=True)
    for command in ("init-watch", "check-published", "init-monitor", "observe", "attach", "submit"):
        task = sub.add_parser(command)
        task.add_argument("state_dir", type=Path)
        if command in ("init-watch", "init-monitor"):
            task.add_argument("--operator", required=True, help="Pinned C2SP type 0x01 log vkey")
        if command == "init-watch":
            task.add_argument("--witness-key", required=True, help="Pinned C2SP type 0x04 witness vkey")
        if command == "init-monitor":
            task.add_argument("--name", required=True, help="Distinct witness name")
            task.add_argument("--peer-key", help="Require this distinct monitor's fresh public receipt on every check")
        if command == "observe":
            task.add_argument("--peer-receipt", type=Path, help="Signed line from the separately pinned monitor")
        if command in ("attach", "submit"):
            task.add_argument("--server-name", default=SERVER)
        if command == "submit":
            task.add_argument("--endpoint", required=True, help="Approved HTTPS add-checkpoint URL")
    args = parser.parse_args()
    if args.action == "verify-peer":
        snapshot = json.loads(read_stdin(), object_pairs_hook=unique)
        leaves, stamp = peer_note(snapshot, args.operator, args.peer_key, read_receipt(args.peer_receipt))
        print(json.dumps({"entries": len(leaves), "receipt_unix_seconds": stamp}, sort_keys=True))
    elif args.action == "init-watch":
        init_watch(args.state_dir, args.operator, args.witness_key)
    elif args.action == "check-published":
        snapshot = json.loads(read_stdin(), object_pairs_hook=unique)
        count, stamp = check_published(args.state_dir, snapshot)
        print(json.dumps({"entries": count, "receipt_unix_seconds": stamp}, sort_keys=True))
    elif args.action == "init-monitor":
        print(init_monitor(args.state_dir, args.operator, args.name, peer=args.peer_key))
    elif args.action == "observe":
        receipt = read_receipt(args.peer_receipt) if args.peer_receipt is not None else None
        print(observe(args.state_dir, json.loads(read_stdin(), object_pairs_hook=unique),
                      peer_receipt=receipt), end="")
    else:
        directory = Directory(args.state_dir, args.server_name)
        if args.action == "submit":
            count = submit(directory, args.endpoint)
        else:
            count = attach(directory, read_stdin())
        print("Witness signature verified and stored for tree size", count)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("Verification failed. Keep the last accepted checkpoint and investigate before retrying.")
