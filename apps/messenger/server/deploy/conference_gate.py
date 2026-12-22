# SPDX-License-Identifier: GPL-3.0-or-later
"""One non-renewable conference grant, in its own network namespace and journal."""
import argparse
import json
import os
from pathlib import Path
import stat
import subprocess
import time

from turn_budget import PRIVATE_DESTINATIONS

NAMESPACE = "vx-sfu"
LOCAL = "10.203.0.2"
INSIDE = "vxsfu0"
MEDIA_PORT = 7882
LIMIT = 1024**3
START = 1797897600
END = 1798761540  # 31 December 2026 23:59 UTC
JOURNAL = Path("/var/lib/vellivex-conference-budget")


def initial_rules():
    # Incoming UDP and outgoing UDP traverse the same counter once each.
    # Both socket bridges connect over TCP loopback. Charge both TCP directions at
    # output only. If the timed set expires there is no unmetered loopback fallback.
    blocked = ", ".join(PRIVATE_DESTINATIONS)
    return f"""create table inet vx_sfu
add set inet vx_sfu enabled {{ type ipv4_addr; flags timeout; }}
add set inet vx_sfu blocked {{ type ipv4_addr; flags interval; auto-merge; elements = {{ {blocked} }}; }}
add chain inet vx_sfu grant
add chain inet vx_sfu in_guard {{ type filter hook input priority filter; policy drop; }}
add chain inet vx_sfu out_guard {{ type filter hook output priority filter; policy drop; }}
add chain inet vx_sfu no_forward {{ type filter hook forward priority filter; policy drop; }}
add rule inet vx_sfu in_guard iifname "lo" ip saddr 127.0.0.1 ip daddr 127.0.0.1 meta l4proto tcp accept
add rule inet vx_sfu in_guard ip saddr @blocked drop
add rule inet vx_sfu in_guard iifname "{INSIDE}" ip daddr {LOCAL} ip daddr @enabled udp dport {MEDIA_PORT} jump grant
add rule inet vx_sfu out_guard oifname "lo" ip saddr @enabled ip daddr 127.0.0.1 tcp dport 7880 jump grant
add rule inet vx_sfu out_guard oifname "lo" ip saddr @enabled ip daddr 127.0.0.1 tcp sport 7880 jump grant
add rule inet vx_sfu out_guard ip daddr @blocked drop
add rule inet vx_sfu out_guard oifname "{INSIDE}" ip saddr {LOCAL} ip saddr @enabled udp sport {MEDIA_PORT} ct state established jump grant
"""


def close_rules():
    return "flush set inet vx_sfu enabled\nflush chain inet vx_sfu grant\n"


def grant_rules(amount, seconds):
    if (type(amount) is not int or not 0 < amount <= LIMIT or type(seconds) is not int
            or not 1 <= seconds <= END - START):
        raise ValueError("Invalid trial grant.")
    # A terminal drop prevents a return to subsequent matches on exhaustion.
    return (f"add rule inet vx_sfu grant quota until {amount} bytes counter accept\n"
            "add rule inet vx_sfu grant drop\n"
            f"add element inet vx_sfu enabled {{ {LOCAL} timeout {seconds}s, 127.0.0.1 timeout {seconds}s }}\n")


def apply(rules):
    subprocess.run(["ip", "netns", "exec", NAMESPACE, "nft", "-f", "-"],
                   input=rules, text=True, check=True, timeout=10)


def issue(amount, *, journal=JOURNAL, clock=time.time, install=apply):
    now = clock()
    if type(amount) is not int or not 0 < amount <= LIMIT or not START <= now < END - 30:
        raise ValueError("Outside the approved conference window or byte limit.")
    journal.mkdir(mode=0o700, exist_ok=True)
    info = journal.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
        raise ValueError("Use a protected, owner-only grant journal.")
    # The reservation is irrevocable even on partial failure, reboot or empty calls.
    fd = os.open(journal / "stockholm-2026-12.used", os.O_WRONLY | os.O_CREAT |
                 os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w") as stream:
        json.dump({"issued": amount, "at": int(now), "end": END}, stream)
        stream.flush()
        os.fsync(stream.fileno())
    fd = os.open(journal, os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    later = clock()
    if later < now:
        raise ValueError("System clock changed during reservation.")
    # Leave time for the short kernel transaction before the absolute shutdown.
    install(grant_rules(amount, int(END - later) - 30))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init")
    commands.add_parser("close")
    grant = commands.add_parser("grant")
    grant.add_argument("--bytes", type=int, required=True)
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error("The service administrator must manage the dedicated namespace.")
    if args.command == "init":
        links = json.loads(subprocess.check_output(["ip", "-n", NAMESPACE, "-j", "link", "show"]))
        if len(links) != 1 or links[0]["ifname"] != "lo" or "UP" in links[0]["flags"]:
            parser.error("Initialize only a fresh disconnected namespace.")
        apply(initial_rules())
    elif args.command == "close":
        apply(close_rules())
    else:
        issue(args.bytes)
