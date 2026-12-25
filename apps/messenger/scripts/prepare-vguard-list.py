#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare a reviewed Echap snapshot offline. Requires PyYAML and cryptography.
Never fetches, signs or publishes automatically. Output is a signed data file only
with --signing-key or the public body for review without that argument.
"""
from argparse import ArgumentParser
from base64 import b64encode, b64decode
from datetime import date, timedelta
from getpass import getpass
from hashlib import sha256
from pathlib import Path
import re
import yaml
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE+5ImlJFOhOLJo7ATzfx3zNlABF4IqzrIKo/KYxnPeBOtFC90gMQxry8gsAhxedoHF7TGITcr+YYebSREMwtcZA=="
LIMIT = 262144


def require(ok):
    if not ok:
        raise SystemExit("The input, revision, key or output is outside the agreed format.")


def prepare(data, source_hash, revision, observed, issued, serial):
    require(0 < len(data) <= 1_048_576 and sha256(data).hexdigest() == source_hash)
    require(re.fullmatch("[a-f0-9]{40}", revision) and observed <= issued)
    require(2026122501 <= serial <= 9999999999)
    records = yaml.safe_load(data)
    require(isinstance(records, list) and 0 < len(records) <= 2000)
    packages, certificates, domains = set(), set(), set()
    for r in records:
        require(isinstance(r, dict) and r.get("type") == "stalkerware")
        for key in ("packages", "certificates", "websites"):
            require(isinstance(r.get(key, []), list))
        for v in r.get("packages", []):
            require(len(v) <= 255 and re.fullmatch(r"[A-Za-z0-9_]+(?:[.][A-Za-z0-9_]+)+", v))
            packages.add(v)
        for v in r.get("certificates", []):
            require(re.fullmatch("[A-F0-9]{40}", v))
            certificates.add(v)
        service = r.get("c2", {})
        require(isinstance(service, dict) and isinstance(service.get("domains", []), list))
        for v in r.get("websites", []) + service.get("domains", []):
            require(v.isascii() and 3 <= len(v) <= 253 and "." in v and not v.split(".")[-1].isdigit())
            require(all(re.fullmatch("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?", s) for s in v.split(".")))
            domains.add(sha256(v.lower().encode("ascii")).hexdigest())
    expiry = issued + timedelta(days=90)
    lines = [f"VELLIVEX-VGUARD-1 {serial} {issued} {expiry} {observed} {revision}", "Echap CC-BY-4.0"]
    for tag, group in (("P", packages), ("C", certificates), ("D", domains)):
        require(group)
        lines.extend(tag + " " + value for value in sorted(group))
    require(len(lines) <= 7500)
    return ("\n".join(lines) + "\n").encode("ascii")


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--observed", required=True, type=date.fromisoformat)
    parser.add_argument("--issued", required=True, type=date.fromisoformat)
    parser.add_argument("--serial", required=True, type=int)
    parser.add_argument("--reviewed-body-sha256")
    parser.add_argument("--signing-key", type=Path)
    parser.add_argument("--previous", type=Path)
    args = parser.parse_args()
    require(args.snapshot.stat().st_size <= 1_048_576)
    body = prepare(args.snapshot.read_bytes(), args.sha256, args.commit, args.observed, args.issued, args.serial)
    require(len(body) + 110 <= LIMIT)
    digest = sha256(body).hexdigest()
    print("Public body SHA-256", digest)
    output = body
    if args.signing_key:
        require(args.reviewed_body_sha256 == digest and args.previous and args.previous.stat().st_size <= LIMIT)
        pub = serialization.load_der_public_key(b64decode(PUBLIC_KEY))
        header, old = args.previous.read_bytes().split(b"\n", 1)
        require(header.startswith(b"VGUARD1 "))
        pub.verify(b64decode(header[8:], validate=True), old, ec.ECDSA(hashes.SHA256()))
        fields = old.decode("ascii").splitlines()[0].split(" ")
        require(fields[0] == "VELLIVEX-VGUARD-1" and int(fields[1]) < args.serial)
        require(date.fromisoformat(fields[2]) <= args.issued and date.fromisoformat(fields[4]) <= args.observed)
        require(args.signing_key.stat().st_size <= 4096)
        key = serialization.load_pem_private_key(args.signing_key.read_bytes(), getpass("Offline signing password ").encode())
        require(key.public_key().public_numbers() == pub.public_numbers())
        signature = key.sign(body, ec.ECDSA(hashes.SHA256()))
        pub.verify(signature, body, ec.ECDSA(hashes.SHA256()))
        output = b"VGUARD1 " + b64encode(signature) + b"\n" + body
    with args.output.open("xb") as dest:
        dest.write(output)


if __name__ == "__main__":
    main()
