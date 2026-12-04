# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare a separate private Synapse configuration for the group capacity release."""
import argparse
import json
import os
from pathlib import Path

from manage import private_read


CAPACITY_MODULE = "vellivex_group_capacity.MessengerGroupCapacity"


def capacity_config(current):
    modules = current["modules"]
    if (current.get("worker_app") or current.get("instance_map") or
            current.get("federation_domain_whitelist") != [] or
            sum(m["module"] == "vellivex_email_auth.EmailCodeModule" for m in modules) != 1):
        raise ValueError("Expected a single-process, local-only Messenger service")
    existing = [module for module in modules if module["module"] == CAPACITY_MODULE]
    entry = {"module": CAPACITY_MODULE, "config": {}}
    if existing and existing != [entry]:
        raise ValueError("Existing group capacity module settings require review")
    limits = current.get("rc_invites", {})
    per_room = limits.get("per_room", {})
    if per_room.get("burst_count", 10) not in (10, 99):
        raise ValueError("Existing per-room invitation burst differs from the pilot default")
    return {
        **current, "modules": modules if existing else [*modules, entry],
        "rc_invites": {**limits, "per_room": {**per_room, "burst_count": 99}},
    }


def stage(original, destination):
    candidate = capacity_config(json.loads(private_read(original)))
    # Refuse existing files, including the running configuration itself.
    fd = os.open(destination, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as output:
            json.dump(candidate, output, indent=2)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
    except BaseException:
        destination.unlink()
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("original", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    stage(args.original, args.destination)
