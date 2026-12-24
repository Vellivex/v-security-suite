#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only inspection for a separate operator-reviewed profile migration."""
import argparse
import json
import os
from pathlib import Path
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import release_contacts as contacts

FILES = ("vellivex_email_auth.py", "vellivex_email_state.py", "vellivex_erasure.py",
         "vellivex_profiles.py", "vellivex_profile_state.py", "vellivex_hardened.py",
         "vellivex_hardened_pilot.py", "deploy/manage.py", "deploy/hardened_pilot.py",
         "deploy/hardened_billing.py")
ROUTES = b"".join(b" /_synapse/client/vellivex/erasure/replace-v1/" + operation
                   for operation in (b"request", b"confirm", b"status"))


def candidate(proxy):
    _, enabled = contacts.ingress(proxy)
    contacts.require(enabled == proxy, "Review the current contact routes before adding profile routes.")
    return proxy.replace(contacts.SUFFIX, contacts.SUFFIX + ROUTES, 1)


def inspect(source, state):
    source, state = source.resolve(), state.resolve()
    stage = contacts.STAGE
    contacts.require(stage != source and not stage.is_relative_to(state), "Use a separate staging checkout.")
    contacts.require(contacts.check_settings(state), "Expected the contact-aware single-process pilot.")
    for name in ("hardened-restore-review", "profile-identity-v1"):
        contacts.require(not os.path.lexists(state / "synapse" / name), "Review pending restore or existing migration.")
    for name, pin in contacts.COMPOSE.items():
        contacts.require(contacts.file_hash(source / "deploy" / name) == pin, "Review the Compose changes first.")
    for name in ("vellivex_contacts.py", "vellivex_contact_state.py"):
        contacts.require(contacts.file_hash(source / name) == contacts.AFTER[name], "Review installed contact modules.")
    files = {}
    for name in FILES:
        data = contacts.read(stage / name, False)
        compile(data, name, "exec")
        before = contacts.file_hash(source / name)
        contacts.require(bool(before) == (name not in ("vellivex_profiles.py", "vellivex_profile_state.py")),
                         "Review missing or partially installed source.")
        files[name] = {"installed": before, "staged": contacts.digest(data)}
    proxy = contacts.read(state / "Caddyfile")
    files["Caddyfile"] = {"installed": contacts.digest(proxy), "staged": contacts.digest(candidate(proxy))}
    return files


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receipt", type=Path)
    parser.add_argument("--verified-sha256")
    args = parser.parse_args()
    try:
        if args.receipt or args.verified_sha256:
            contacts.verified_backup(args.receipt, args.verified_sha256)
        print(json.dumps(inspect(contacts.SOURCE, contacts.STATE), indent=2, sort_keys=True))
        print("Inspection only. Independently compare all hashes and verify backup, idle calls and maintenance approval.")
    except contacts.Refused as error:
        sys.exit(str(error))
    except Exception:
        sys.exit("Profile staging inspection failed. Review the private release and deployment locally.")
