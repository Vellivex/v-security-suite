# SPDX-License-Identifier: GPL-3.0-or-later
"""Install the server-only pilot follow-up over the reviewed Alpha15 broker, or roll it back."""
import argparse
import os
from pathlib import Path
import sys

import manage
import release_broker as broker
from vellivex_hardened_pilot import pin, signing_key

BASE = Path(__file__).resolve().parents[1]
RELEASE_PIN = "c86f7391155d662592f79f9d75b484afe810182aa44a8c0be603ad774746d16f"
MANAGER = "80be79cdcab2e648e926804d8dbff5990f9706288155b03cf3860e1016d4f97e"
ORIGINAL = "a4745af3396fb0aab6a7aca7eb25fa35528c4f4f53f660c168d7d6f7034b4c8c"
MODULE = "vellivex_hardened.py"
MANAGER_FILE = "deploy/manage.py"
ORIGINALS = {MODULE: ORIGINAL, MANAGER_FILE: MANAGER}
FILES = {
    'vellivex_hardened_pilot.py': 'c703cf63dddda0d169e7beb5d0e07e06eeac449042a2b5b517546da8b09656f8',
    'deploy/hardened_pilot.py': 'fef148c1b50ae72a7cc6745b5b49ae753d92dc08d9a0ef6b82d5536ae83131d9',
    'vellivex_hardened.py': '634ba389ac13e4d143e82338e1a53491e2d1abaff66d1796bf9aaaab887ec210',
    'deploy/manage.py': 'f8ea90661fa2d0876742603e0b1692973595ca18832a78ba99e5d24c8ff44797',
}


def inspect():
    state = {}
    for name, expected in FILES.items():
        if broker.source_hash(BASE / name) != expected:
            raise ValueError("Staged pilot source differs from the reviewed release")
        state[name] = broker.source_hash(broker.SOURCE / name)
        if state[name] not in (expected, ORIGINALS.get(name)):
            raise ValueError("Installed broker differs from both reviewed versions")
    return state


def apply(stack, mode, archive=None, release_pin=None):
    before = inspect()
    saved = stack.state / "alpha15-grandfather-originals"
    if BASE.resolve() == broker.SOURCE.resolve():
        raise ValueError("Stage the release outside the running source tree")
    if mode == "preflight":
        broker.probe(True)
        print("Alpha15 source, account-upgrade payload and existing authenticated routes verified.")
        return
    if mode == "install":
        if broker.source_hash(release_pin) != RELEASE_PIN:
            raise ValueError("Use the original Android Alpha15 public issuer file")
        if pin(signing_key(stack.state / "synapse")) != release_pin.read_text(encoding="ascii").strip():
            raise ValueError("Server issuer and Android key differ")
        broker.require_archive(archive)
        saved.mkdir(mode=0o700, exist_ok=True)
        for name, original in ORIGINALS.items():
            path = saved / Path(name).name
            if not path.exists() and before[name] == original:
                broker.write_private(path, (broker.SOURCE / name).read_bytes())
    for name, original in ORIGINALS.items():
        if broker.source_hash(saved / Path(name).name) != original:
            raise ValueError("Expected the original Alpha15 rollback copies")
    proxy_hash = broker.source_hash(broker.PROXY)

    def rollback():
        broker.stop_broker(stack)
        inspect()
        for name in ORIGINALS:
            if name == MANAGER_FILE and (stack.state / "synapse/hardened-grandfather.sqlite").is_file():
                continue  # Active memberships must stay in encrypted backups after a broker rollback.
            broker.write_private(broker.SOURCE / name, (saved / Path(name).name).read_bytes(), 0o644)
        for name in FILES:
            if name not in ORIGINALS:
                (broker.SOURCE / name).unlink(missing_ok=True)
        broker.start_broker(stack)
        broker.wait_probe(True)

    if mode == "rollback":
        rollback()
    else:
        try:
            broker.stop_broker(stack)
            for name in FILES:
                broker.write_private(broker.SOURCE / name, (BASE / name).read_bytes(), 0o644)
            if inspect() != FILES:
                raise ValueError("Installed pilot source validation failed")
            broker.start_broker(stack)
            broker.wait_probe(True)
        except BaseException:
            rollback()
            raise
    if broker.source_hash(broker.PROXY) != proxy_hash:
        raise RuntimeError("The existing ingress configuration changed independently during the operation")
    print("Synapse is healthy. Existing ingress verified.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    cmds = parser.add_subparsers(dest="action", required=True)
    cmds.add_parser("preflight")
    install = cmds.add_parser("install")
    install.add_argument("--verified-archive", type=Path, required=True)
    install.add_argument("--public-key", type=Path, required=True)
    cmds.add_parser("rollback")
    args = parser.parse_args()
    if os.getuid() == 0 or broker.STATE.stat().st_uid != os.getuid():
        raise ValueError("Use the existing deployment owner")
    if broker.source_hash(broker.SOURCE / "deploy/manage.py") not in (MANAGER, FILES["deploy/manage.py"]):
        raise ValueError("Existing deployment manager differs from Alpha15")
    manager = broker.load_manager()
    stack = manager.Stack(broker.STATE)
    if stack.meta["domain"] != broker.DOMAIN or stack.meta["mode"] != "tunnel":
        raise ValueError("Deployment identity differs from the production Messenger pilot")
    with manager.locked(stack.state):
        apply(stack, args.action, getattr(args, "verified_archive", None), getattr(args, "public_key", None))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print("Pilot release stopped.", str(error), file=sys.stderr)
        sys.exit(1)
