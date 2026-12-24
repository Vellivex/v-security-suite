# SPDX-License-Identifier: GPL-3.0-or-later
"""Provision a closed conference namespace or remove that exact namespace. No grant, DNS or cloud operations."""
import argparse
import fcntl
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess

from conference_gate import INSIDE, LOCAL, MEDIA_PORT, NAMESPACE, apply, close_rules, initial_rules
from turn_stage import stockholm_host, trial_host

HOST = "vxsfu-host"
SUBNET = ipaddress.IPv4Network(LOCAL + "/30", strict=False)
GATEWAY = str(SUBNET[1])
RECEIPT = Path("/run/vellivex-sfu-network.json")


def run(*args, **kw):
    return subprocess.run(args, check=True, capture_output=True, text=True, timeout=20, **kw).stdout


def exists(*args):
    return subprocess.run(args, capture_output=True, timeout=10).returncode == 0


def rules(nic, private):
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]{0,14}", nic):
        raise ValueError("Invalid uplink.")
    private = str(ipaddress.IPv4Address(private))
    port = str(MEDIA_PORT)
    # The reverse flow uses conntrack's existing DNAT mapping. No general namespace SNAT.
    script = f"""create table ip vx_sfu_nat
add chain ip vx_sfu_nat inbound {{ type nat hook prerouting priority -112; policy accept; }}
add rule ip vx_sfu_nat inbound iifname "{nic}" ip daddr {private} udp dport {port} dnat to {LOCAL}
add chain ip vx_sfu_nat isolate {{ type filter hook forward priority -10; policy accept; }}
add rule ip vx_sfu_nat isolate oifname "{HOST}" iifname != "{nic}" drop
add rule ip vx_sfu_nat isolate iifname "{HOST}" oifname != "{nic}" drop
"""
    tag = ["-m", "comment", "--comment", "vellivex-sfu-v1", "-j", "ACCEPT"]
    return script, [
        ["-i", nic, "-o", HOST, "-d", LOCAL, "-p", "udp", "--dport", port, "-m", "conntrack",
         "--ctstate", "DNAT", *tag],
        ["-i", HOST, "-o", nic, "-s", LOCAL, "-p", "udp", "--sport", port, "-m", "conntrack",
         "--ctstate", "ESTABLISHED", *tag],
    ]


def down():
    record = json.loads(RECEIPT.read_text())
    _, forwards = rules(record["uplink"], record["private"])
    ns = Path("/run/netns", NAMESPACE)
    if ns.exists():
        if ns.stat().st_ino != record["inode"]:
            raise ValueError("Namespace was replaced. Inspect manually.")
        if exists("ip", "netns", "exec", NAMESPACE, "nft", "list", "table", "inet", "vx_sfu"):
            apply(close_rules())
        if run("ip", "netns", "pids", NAMESPACE).strip():
            raise ValueError("Stop the conference sockets and processes before removing the namespace.")
    if exists("nft", "list", "table", "ip", "vx_sfu_nat"):
        run("nft", "delete", "table", "ip", "vx_sfu_nat")
    for rule in forwards:
        if exists("iptables", "-w", "-C", "DOCKER-USER", *rule):
            run("iptables", "-w", "-D", "DOCKER-USER", *rule)
    if ns.exists():
        # Deleting this namespace also removes its veth peer.
        run("ip", "netns", "delete", NAMESPACE)
    RECEIPT.unlink()


def up(uplink, private, public, *, monthly=False):
    if monthly:
        # Recreate only a closed namespace on the approved host. This grants no bytes.
        from call_months import Calendar
        stockholm_host(public)
        budget = Calendar()
        with budget.locked():
            record, now, end = budget.current()
            if not record or now["utc"] >= end:
                raise ValueError("No approved calendar month is active.")
    else:
        trial_host(public)
    script, forwards = rules(uplink, private)
    links = json.loads(run("ip", "-j", "-4", "addr", "show", "dev", uplink))
    routes = json.loads(run("ip", "-j", "-4", "route", "show", "table", "all"))
    if not any(addr.get("local") == private for link in links for addr in link["addr_info"]):
        raise ValueError("Unexpected host IPv4.")
    if any(ipaddress.IPv4Network(x["dst"], strict=False).overlaps(SUBNET) for x in routes
           if x.get("dst") not in (None, "default", "0.0.0.0/0")):
        raise ValueError("Conference subnet overlaps an existing route.")
    if (Path("/proc/sys/net/ipv4/ip_forward").read_text().strip() != "1"
            or not exists("iptables", "-w", "-S", "DOCKER-USER")
            or exists("ip", "link", "show", HOST) or RECEIPT.exists()
            or exists("nft", "list", "table", "ip", "vx_sfu_nat")
            or any(exists("iptables", "-w", "-C", "DOCKER-USER", *rule) for rule in forwards)
            or run("ss", "-H", "-lun", "sport", "=", ":" + str(MEDIA_PORT))):
        raise ValueError("Unsupported network state or conference port already in use.")
    run("ip", "netns", "add", NAMESPACE)
    with RECEIPT.open("x") as record:
        json.dump(dict(uplink=uplink, private=private, inode=Path("/run/netns", NAMESPACE).stat().st_ino), record)
    try:
        apply(initial_rules())
        run("ip", "link", "add", HOST, "type", "veth", "peer", "name", INSIDE, "netns", NAMESPACE)
        run("ip", "addr", "add", GATEWAY + "/30", "dev", HOST)
        run("ip", "-n", NAMESPACE, "addr", "add", LOCAL + "/30", "dev", INSIDE)
        for dev in ("lo", INSIDE):
            run("ip", "-n", NAMESPACE, "link", "set", dev, "up")
        run("ip", "-n", NAMESPACE, "route", "add", "default", "via", GATEWAY)
        run("ip", "link", "set", HOST, "up")
        run("nft", "-f", "-", input=script)
        for rule in forwards:
            run("iptables", "-w", "-I", "DOCKER-USER", "1", *rule)
    except BaseException:
        down()
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    create = sub.add_parser("up")
    for field in ("uplink", "private", "public"):
        create.add_argument("--" + field, required=True)
    create.add_argument("--monthly", action="store_true", help="Rebuild closed under an active month approval.")
    sub.add_parser("down")
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error("Run as the host network administrator.")
    os.umask(0o077)
    with open("/run/vellivex-sfu-network.lock", "a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if args.command == "up":
            up(args.uplink, args.private, args.public, monthly=args.monthly)
        else:
            down()
