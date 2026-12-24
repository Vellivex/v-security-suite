#!/usr/bin/env python3
"""Stage a separate, unreleased coturn pilot; publish discovery only on explicit request."""
import argparse
import hashlib
import time
import ipaddress
import json
import os
from pathlib import Path
import secrets

from turn_budget import ADDRESS, PRIVATE_DESTINATIONS

DOMAIN = "turn.vellivex.com"
KEY_PATH = "/data/vellivex-turn-secret"
SYSTEM_NAME = "vellivex-turn-pilot.service"
TURN_KEYS = {"turn_uris", "turn_user_lifetime", "turn_allow_guests", "turn_shared_secret_path"}


def file_new(path, data):
    descriptor = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf8") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())


def safe_unit_path(text):
    path = Path(text)
    if not path.is_absolute() or not all(c.isalnum() or c in "/._-" for c in str(path)):
        raise ValueError("Use a plain absolute certificate or key path.")
    return str(path)


STOCKHOLM_HOST_DIGEST = "df0c6f26b374260a62b70623e35e23ba636fa5b17928d90c28db211e812c11c3"
TRIAL_END = 1798761600  # 1 January 2027 at 00:00 UTC
FIRST_MONTH = "2027-02"


def stockholm_host(public):
    """Validate the existing host independently of any grant or trial dates."""
    if not ipaddress.IPv4Address(public).is_global:
        raise ValueError("Use the existing instance public IPv4.")
    hostname = "ec2-" + public.replace(".", "-") + ".eu-north-1.compute.amazonaws.com"
    if hashlib.sha256(hostname.encode("ascii")).hexdigest() != STOCKHOLM_HOST_DIGEST:
        raise ValueError("This address does not belong to the approved relay stage.")
    return hostname


def trial_host(public, *, withdraw=False):
    hostname = stockholm_host(public)
    if not withdraw and not 1797897600 <= time.time() < TRIAL_END:
        raise ValueError("The approval for this stage is outside its test period.")
    return hostname


def stage(path, public, certificate=None, private_key=None, *, stockholm=False, monthly=False):
    if not ipaddress.IPv4Address(public).is_global:
        raise ValueError("Use the existing instance public IPv4.")
    if bool(certificate) != bool(private_key):
        raise ValueError("TLS needs an existing certificate and matching key.")
    if monthly:
        # Offline candidate only. Neither this file nor discovery is a network grant.
        host = stockholm_host(public)
        stockholm = True
    else:
        host = trial_host(public) if stockholm else DOMAIN
    if stockholm and certificate:
        raise ValueError("The Stockholm relay only permits port 3478.")
    # A previous or incomplete stage cannot be overwritten or reused accidentally.
    path.mkdir(mode=0o700)
    key = secrets.token_hex(32)
    file_new(path/"turn-secret", key+"\n")
    settings = [
        "listening-ip="+ADDRESS,"relay-ip="+public,
        "listening-port=3478","min-port=49160","max-port=49191","realm="+DOMAIN,
        "use-auth-secret","static-auth-secret="+key,"fingerprint","no-cli","no-dtls","no-tcp-relay",
        "no-multicast-peers","no-auth-pings","stale-nonce=600","relay-threads=1","user-quota=4",
        # Coturn reserves bandwidth per allocation. Leave space for the old
        # pair and both new routes without increasing the total budget.
        "total-quota=8","max-bps=96000" if stockholm else "max-bps=256000",
        "bps-capacity=1000000","max-allocate-lifetime=600",
        "pidfile=/run/vellivex-turn-pilot/coturn.pid","log-file=/dev/null","simple-log","no-stdout-log",
    ]
    for block in PRIVATE_DESTINATIONS:
        net=ipaddress.IPv4Network(block)
        settings.append(f"denied-peer-ip={net.network_address}-{net.broadcast_address}")
    tls_credentials=[]
    urls=[f"turn:{host}:3478?transport=udp",f"turn:{host}:3478?transport=tcp"]
    if certificate:
        settings += ["tls-listening-port=5349","no-tlsv1","no-tlsv1_1",
                     f"cert=/run/credentials/{SYSTEM_NAME}/cert",f"pkey=/run/credentials/{SYSTEM_NAME}/key"]
        tls_credentials=[f"LoadCredential=cert:{safe_unit_path(certificate)}",f"LoadCredential=key:{safe_unit_path(private_key)}"]
        urls.append(f"turns:{DOMAIN}:5349?transport=tcp")
    else:
        settings.append("no-tls")
    file_new(path/"turn.conf","\n".join(settings)+"\n")
    file_new(path/"synapse-turn.json",json.dumps(dict(turn_uris=urls,turn_user_lifetime="1h",
             turn_allow_guests=False,turn_shared_secret_path=KEY_PATH),indent=2)+"\n")
    file_new(path/SYSTEM_NAME,"\n".join([
        "[Unit]","Description=Vellivex budget-limited call media relay","After=network-online.target docker.service",
        "ConditionPathExists=/run/netns/vx-turn","ConditionPathExists=/etc/vellivex-turn-pilot/turn.conf","",
        "[Service]","Type=simple","DynamicUser=yes","NetworkNamespacePath=/run/netns/vx-turn",
        "LoadCredential=turn.conf:/etc/vellivex-turn-pilot/turn.conf",*tls_credentials,
        "ExecStart=/usr/bin/turnserver -c %d/turn.conf","Restart=no","RuntimeDirectory=vellivex-turn-pilot",
        "UMask=0077","NoNewPrivileges=yes","CapabilityBoundingSet=","PrivateTmp=yes","PrivateDevices=yes",
        "ProtectSystem=strict","ProtectHome=yes","RestrictAddressFamilies=AF_INET AF_UNIX AF_NETLINK",
        "MemoryMax=128M","TasksMax=32","CPUQuota=25%","StandardOutput=null","StandardError=null","",
    ]))


def discovery(path, state, enable, reload_synapse=None, *, stockholm_ip=None, approved_month=None):
    from manage import atomic_write, locked, private_read, write_config
    with locked(state):
        target = state/"synapse/homeserver.yaml"
        original = private_read(target, strip=False)
        current = json.loads(original)
        update = json.loads(private_read(path/"synapse-turn.json"))
        if approved_month is not None:
            if (not enable or not stockholm_ip or approved_month < FIRST_MONTH or
                    approved_month != time.strftime("%Y-%m", time.gmtime(time.time()))):
                raise ValueError("Publish only for this approved UTC month on the Stockholm host.")
            host = stockholm_host(stockholm_ip)
        else:
            host = trial_host(stockholm_ip, withdraw=not enable) if stockholm_ip else DOMAIN
        plain = [f"turn:{host}:3478?transport=udp", f"turn:{host}:3478?transport=tcp"]
        with_tls = [*plain, f"turns:{DOMAIN}:5349?transport=tcp"]
        if (set(update) != TURN_KEYS or update["turn_shared_secret_path"] != KEY_PATH
                or update["turn_allow_guests"] is not False or update["turn_user_lifetime"] != "1h"
                or update["turn_uris"] not in (plain, with_tls)
                or (stockholm_ip and update["turn_uris"] != plain)):
            raise ValueError("Unrecognized TURN staging bundle.")
        existing = {k:v for k,v in current.items() if k.startswith("turn_")}
        secret_file = target.parent / KEY_PATH.split("/")[-1]
        staged_key = private_read(path/"turn-secret")
        prior_secret = private_read(secret_file) if secret_file.exists() else None
        if existing and existing != update:
            raise ValueError("The live TURN settings do not match this stage.")
        if prior_secret is not None and prior_secret != staged_key:
            raise ValueError("The live TURN secret belongs to a different stage.")
        if enable:
            current.update(update)
        else:
            for key in TURN_KEYS:
                current.pop(key, None)
        try:
            if enable and prior_secret is None:
                file_new(secret_file, staged_key + "\n")
            write_config(target, current)
            if reload_synapse is not None:
                reload_synapse()
            if not enable:
                secret_file.unlink(missing_ok=True)
        except Exception:
            atomic_write(target, original)
            if prior_secret is None:
                secret_file.unlink(missing_ok=True)
            else:
                atomic_write(secret_file, prior_secret + "\n")
            if reload_synapse is not None:
                reload_synapse()
            raise


def main():
    p=argparse.ArgumentParser(description=__doc__)
    modes=p.add_subparsers(dest="cmd",required=True)
    make=modes.add_parser("stage")
    make.add_argument("--public-ip",required=True); make.add_argument("--tls-cert"); make.add_argument("--tls-key")
    modes_host = make.add_mutually_exclusive_group()
    modes_host.add_argument("--stockholm-trial", action="store_true")
    modes_host.add_argument("--stockholm-monthly", action="store_true", help="Stage a pinned offline candidate.")
    publish = modes.add_parser("publish-discovery")
    publish.add_argument("--approved-month", help="Explicitly publish the pinned endpoint after a monthly grant.")
    for mode in (make, publish, modes.add_parser("withdraw-discovery")):
        mode.add_argument("--stage-dir",type=Path,required=True)
        if mode is not make:
            mode.add_argument("--stockholm-ip", help="Use the pinned temporary hostname for this existing instance IPv4.")
            mode.add_argument("--state-dir", type=Path, required=True)
            mode.add_argument("--reload-synapse", action="store_true",
                              help="Reload and health-check the existing Synapse project. Roll back on failure.")
    args=p.parse_args()
    os.umask(0o077)
    if args.cmd=="stage":
        stage(args.stage_dir, args.public_ip, args.tls_cert, args.tls_key,
              stockholm=args.stockholm_trial, monthly=args.stockholm_monthly)
    else:
        from manage import Stack
        reload_synapse = Stack(args.state_dir.absolute()).reload_synapse if args.reload_synapse else None
        discovery(args.stage_dir, args.state_dir, args.cmd == "publish-discovery", reload_synapse,
                  stockholm_ip=args.stockholm_ip, approved_month=getattr(args, "approved_month", None))
    print("The requested TURN configuration operation completed.")


if __name__=="__main__":
    main()
