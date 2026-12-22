#!/usr/bin/env python3
"""Prepare or remove the pilot namespace on an existing IPv4 Docker host. Never modifies AWS or DNS."""
import argparse
import fcntl
from ipaddress import IPv4Address, IPv4Network
import json
import os
from pathlib import Path
import re
import subprocess

from turn_budget import ADDRESS, NAMESPACE, nft, initial_rules, closed_rules

VETH = "vxturn-host"
INSIDE = "vxturn0"
GATEWAY = "192.0.2.1"
SUBNET = "192.0.2.0/30"
MARK = "vellivex-bounded-turn-v1"
STATE = Path("/run/vellivex-turn-network.json")


def run(*args, **kwargs):
    return subprocess.run(args, text=True, check=True, **kwargs)


def exist(*args):
    return subprocess.run(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def routes(cfg):
    nic, private, public = cfg["uplink"], cfg["private"], cfg["public"]
    mapping = ["udp dport { 3478, 49160-49191 }", "tcp dport 3478"]
    if cfg["tls"]:
        mapping.append("tcp dport 5349")
    prefix = 'add rule ip vxturn_nat preroute iifname "' + nic + '" ip daddr ' + private + ' '
    return "\n".join([
        "add table ip vxturn_nat",
        "add chain ip vxturn_nat preroute { type nat hook prerouting priority -110; policy accept; }",
        *(prefix + ports + " dnat to " + ADDRESS for ports in mapping),
        "add chain ip vxturn_nat postroute { type nat hook postrouting priority 95; policy accept; }",
        f'add rule ip vxturn_nat postroute ip saddr {ADDRESS} oifname "{nic}" snat to {private}',
    ]) + "\n"


def self_relay_rules(public):
    # Keep the advertised relay address on loopback. Two allocations on
    # the same relay can use that address directly, without double NAT.
    # Translate only at the namespace edge, inside both byte gates.
    public = str(IPv4Address(public))
    return f"""add table ip vx_self
add chain ip vx_self pre {{ type nat hook prerouting priority dstnat; policy accept; }}
add rule ip vx_self pre iifname != "lo" ip daddr {ADDRESS} udp dport 49160-49191 dnat to {public}
add chain ip vx_self post {{ type nat hook postrouting priority srcnat; policy accept; }}
add rule ip vx_self post oifname != "lo" ip saddr {public} udp sport 49160-49191 snat to {ADDRESS}
"""


def forwarding(cfg):
    tag = ["-m", "comment", "--comment", MARK, "-j", "ACCEPT"]
    nic = cfg["uplink"]
    base = ["-i", nic, "-o", VETH, "-d", ADDRESS]
    tcp = "3478,5349" if cfg["tls"] else "3478"
    return [
        base + ["-p", "udp", "-m", "multiport", "--dports", "3478,49160:49191"] + tag,
        base + ["-p", "tcp", "-m", "multiport", "--dports", tcp] + tag,
        base + ["-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED"] + tag,
        ["-i", VETH, "-o", nic, "-s", ADDRESS] + tag,
    ]


def down(cfg):
    # Removing public NAT and stopping the isolated daemon do not touch the Messenger stack.
    if Path("/run/netns", NAMESPACE).exists():
        subprocess.run(["ip", "netns", "exec", NAMESPACE, "nft", "-f", "-"],
                       input=closed_rules(), text=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if exist("systemctl", "is-active", "--quiet", "vellivex-turn-pilot.service"):
        run("systemctl", "stop", "vellivex-turn-pilot.service")
    if exist("nft", "list", "table", "ip", "vxturn_nat"):
        run("nft", "delete", "table", "ip", "vxturn_nat")
    for rule in forwarding(cfg):
        if exist("iptables", "-w", "-C", "DOCKER-USER", *rule):
            run("iptables", "-w", "-D", "DOCKER-USER", *rule)
    if exist("ip", "link", "show", VETH):
        run("ip", "link", "delete", VETH)
    if Path("/run/netns", NAMESPACE).exists():
        run("ip", "netns", "delete", NAMESPACE)
    STATE.unlink(missing_ok=True)


def up(cfg):
    nic = cfg["uplink"]
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_.-]{0,14}", nic):
        raise ValueError("Invalid uplink.")
    for key in ("private", "public"):
        cfg[key] = str(IPv4Address(cfg[key]))
    if not IPv4Address(cfg["public"]).is_global:
        raise ValueError("Supply the verified existing publicly routable IPv4 address.")
    local = json.loads(run("ip", "-j", "-4", "addr", "show", "dev", nic, capture_output=True).stdout)
    if not any(addr["local"] == cfg["private"] for link in local for addr in link["addr_info"]):
        raise ValueError("The existing private IPv4 must belong to the selected uplink.")
    if Path("/proc/sys/net/ipv4/ip_forward").read_text().strip() != "1" or not exist("iptables","-w","-S","DOCKER-USER"):
        raise ValueError("The supported Docker host must already forward IPv4 through DOCKER-USER.")
    if exist("nft","list","table","ip","vxturn_nat") or exist("ip","link","show",VETH) or Path("/run/netns",NAMESPACE).exists():
        raise ValueError("Pilot network names are already in use.")
    routes_now = json.loads(run("ip","-j","-4","route","show","table","all",capture_output=True).stdout)
    if any(IPv4Network(r["dst"], strict=False).overlaps(IPv4Network(SUBNET)) for r in routes_now
           if r.get("dst") and r["dst"] != "default" and not r["dst"].startswith("0.0.0.0/0")):
        raise ValueError("Pilot private subnet overlaps an existing route.")
    if run("ss","-H","-lntu",capture_output=True).stdout:
        for line in run("ss","-H","-lntu",capture_output=True).stdout.splitlines():
            port = line.split()[4].rsplit(":",1)[-1]
            if port.isdigit() and (int(port) in ({3478,5349} if cfg["tls"] else {3478}) or 49160 <= int(port) <= 49191):
                raise ValueError("A pilot listener or relay port is already in use.")
    with STATE.open("x") as stream:
        json.dump(cfg,stream)
    try:
        run("ip","netns","add",NAMESPACE)
        nft(initial_rules())
        nft(self_relay_rules(cfg["public"]))
        run("ip","link","add",VETH,"type","veth","peer","name",INSIDE,"netns",NAMESPACE)
        run("ip","addr","add",GATEWAY+"/30","dev",VETH)
        run("ip","-n",NAMESPACE,"addr","add",ADDRESS+"/30","dev",INSIDE)
        for name in ("lo",INSIDE):
            run("ip","-n",NAMESPACE,"link","set",name,"up")
        run("ip", "-n", NAMESPACE, "route", "add", "local", cfg["public"] + "/32", "dev", "lo")
        run("ip","-n",NAMESPACE,"route","add","default","via",GATEWAY)
        run("ip","link","set",VETH,"up")
        for rule in forwarding(cfg):
            run("iptables","-w","-I","DOCKER-USER","1",*rule)
        run("nft","-f","-",input=routes(cfg))
    except BaseException:
        down(cfg)
        raise


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    sub=parser.add_subparsers(dest="cmd",required=True)
    add=sub.add_parser("up")
    for field in ("uplink","private","public"):
        add.add_argument("--"+field,required=True)
    add.add_argument("--tls",action="store_true",help="Publish TURN/TLS TCP 5349 only with an existing valid certificate.")
    sub.add_parser("down")
    args=parser.parse_args()
    if os.geteuid()!=0:
        parser.error("Requires root on the explicitly selected host.")
    os.umask(0o077)
    with Path("/run/vellivex-turn-network.lock").open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if args.cmd == "up":
            up(dict(uplink=args.uplink, private=args.private, public=args.public, tls=args.tls))
        elif STATE.exists():
            down(json.loads(STATE.read_text()))


if __name__=="__main__":
    main()
