# SPDX-License-Identifier: GPL-3.0-or-later
"""Produce offline conference candidates. Never edits a service, opens a port or issues a grant."""
import argparse
from copy import deepcopy
from ipaddress import IPv4Address, IPv4Network
import json
from pathlib import Path
import stat
from tempfile import TemporaryDirectory

from conference_capacity import estimate
from conference_gate import LIMIT, LOCAL, MEDIA_PORT
from conference_units import render
from manage import check_private, fsync_tree, private_read, write_config, atomic_write
from release_contacts import DOMAIN, MODULES, Refused, ingress
from turn_stage import stockholm_host, trial_host

GROUP = "vellivex_group_calls.GroupCallRelay"
SOCKET = "unix//run/vellivex-sfu/signal.sock"
ORIGIN = "https://" + DOMAIN
SIGNAL = "wss://" + DOMAIN
BASE = "/_synapse/client/vellivex/conference/v1/"
TOKEN_ROUTES = ("/_matrix/client/v1/rtc/livekit/get_token",
                "/_matrix/client/unstable/io.element.msc4195/rtc/livekit/get_token")
PRIVATE = tuple(map(IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))


def resources(*, seconds=600, video_kbps=400, remote_videos=1, approved_bytes=LIMIT):
    """Model one busy room. The separately reserved TURN budget contributes zero bytes here."""
    if type(approved_bytes) is not int or not 0 <= approved_bytes <= LIMIT:
        raise ValueError("Specify a non-negative independent conference budget.")
    usage = estimate(people=20, seconds=seconds, audio_kbps=40, video_kbps=video_kbps,
                     remote_videos=remote_videos, overhead_percent=25)
    return dict(people=20, seconds=seconds, rooms=1, audio_kbps=40, video_kbps=video_kbps,
                remote_videos=remote_videos, overhead_percent=25, **usage,
                separate_conference_bytes=approved_bytes,
                media_estimate_below_separate_budget=usage["combined_bytes"] < approved_bytes,
                seconds_at_estimated_combined_rate=approved_bytes * seconds // usage["combined_bytes"],
                approved_turn_bytes_available_to_conference=0, activation_enabled=False,
                outstanding_checks=["measured CPU and memory headroom", "authenticated external ICE and media",
                                    "private control socket and edge log review", "verified backup and recovery",
                                    "independent non-renewing signalling and media traffic limit",
                                    "approved media ingress and maintenance window"])


def synapse_candidate(current):
    """Modify an in-memory copy only. Reject old, overlapping or distributed configurations."""
    items = current["modules"]
    if (current["server_name"] != DOMAIN or current.get("public_baseurl") not in (ORIGIN, ORIGIN + "/")
            or current.get("worker_app") or current.get("instance_map") or current.get("workers")
            or current.get("federation_domain_whitelist") != [] or current.get("allow_guest_access") is not False
            or current.get("enable_registration") is not False or current.get("allow_public_rooms_without_auth") is not False
            or len(items) != len(MODULES) or {entry["module"] for entry in items} != MODULES
            or "matrix_rtc" in current or "msc4143_enabled" in current.get("experimental_features", {})):
        raise ValueError("Expected the reviewed local-only, single-process Messenger service.")
    result = deepcopy(current)
    entry = next(item for item in result["modules"] if item["module"] == GROUP)
    if entry["config"] != {}:
        raise ValueError("Existing group-call configuration requires review.")
    entry["config"]["conference"] = {
        "control_url": "http://127.0.0.1:7880", "control_socket": "/run/vellivex-sfu/control.sock",
        "service_url": ORIGIN, "sfu_url": SIGNAL,
        "key_file": "/run/secrets/conference-api-key", "secret_file": "/run/secrets/conference-api-secret",
        "volatile_membership": True, "max_rooms": 1,
    }
    result.setdefault("experimental_features", {})["msc4143_enabled"] = True
    result["matrix_rtc"] = {"transports": [{"type": "livekit", "url": SIGNAL}]}
    return result


def media_candidate(public, local, *, monthly=False):
    """Keep control on loopback. The dedicated network interface is for UDP media only."""
    address, interface = IPv4Address(public), IPv4Address(local)
    if (not address.is_global or address.is_multicast or address.is_reserved
            or not any(interface in network for network in PRIVATE)):
        raise ValueError("Expected a public Stockholm IPv4 and private media interface IPv4.")
    discovery = stockholm_host(str(address)) if monthly else trial_host(str(address))
    # An empty list makes LiveKit advertise third-party STUN. Android still filters by the
    # signalling hostname and therefore will omit the approved but distinct EC2 hostname.
    return {
        "port": 7880, "bind_addresses": ["127.0.0.1"], "key_file": "/run/secrets/conference-livekit-keys",
        "rtc": {"node_ip": str(address), "use_external_ip": False, "advertise_internal_ip": False,
                "stun_servers": [discovery + ":3478"], "enable_loopback_candidate": False,
                "tcp_port": 0, "udp_port": MEDIA_PORT, "use_ice_lite": True, "ips": {"includes": [str(interface) + "/32"]}},
        "turn": {"enabled": False}, "room": {"auto_create": False, "max_participants": 20},
        "logging": {"level": "error"},
    }


def proxy_candidate(raw):
    """Preserve the reviewed tunnel and existing call handlers. Only allow LiveKit signalling."""
    _, installed = ingress(raw)
    if raw != installed:
        raise ValueError("Install and verify the account-service routes before staging conferences.")
    lines = raw.decode().splitlines(keepends=True)
    matrix = next(i for i, line in enumerate(lines) if line.lstrip().startswith("@matrix path "))
    if ("http://" + DOMAIN + " {") not in raw.decode().splitlines() or "CF-Connecting-IP" not in raw.decode():
        raise ValueError("Expected the Messenger tunnel origin.")
    lines[matrix] = lines[matrix].rstrip("\r\n") + " " + BASE + "devices\n"
    start = next(i for i, line in enumerate(lines) if line.strip() == "handle @matrix {")
    lines.insert(start + 1, "        @ticket path " + " ".join(TOKEN_ROUTES) + "\n"
                 "        rewrite @ticket " + BASE + "token\n")
    # The edge proxy must only see the signal socket. Never expose the control API,
    # recording endpoints or credentials on a shared Docker network.
    lines.insert(start, """    @conferenceSignal {
        method GET
        path /rtc /rtc/validate /rtc/v1 /rtc/v1/validate
    }
    handle @conferenceSignal {
        @missingEdge not header CF-Connecting-IP *
        respond @missingEdge 403
        reverse_proxy """ + SOCKET + """ {
            header_up -Cookie
            header_up -Forwarded
            header_up -X-Forwarded-For
            header_up -CF-Connecting-IP
        }
    }
""")
    return "".join(lines)


def stage(snapshot, destination, public, synapse_uid, *, monthly=False, **limits):
    """Read a frozen private snapshot and write only the additions plus a candidate Caddyfile."""
    check_private(snapshot.lstat(), stat.S_ISDIR, snapshot)
    check_private(destination.parent.lstat(), stat.S_ISDIR, destination.parent)
    if destination.exists() or destination.is_symlink():
        raise ValueError("Use a new destination.")
    if snapshot.resolve() in destination.resolve().parents:
        raise ValueError("Keep the destination outside the source snapshot.")
    media = media_candidate(public, LOCAL, monthly=monthly)
    units = render(synapse_uid)
    proxy = proxy_candidate(private_read(snapshot / "Caddyfile", strip=False).encode())
    synapse = synapse_candidate(json.loads(private_read(snapshot / "homeserver.yaml")))
    relay = next(item for item in synapse["modules"] if item["module"] == GROUP)
    # No copies of SMTP, TURN, database or user data. This is a fragment, never a full homeserver file.
    changes = {"experimental_features": {"msc4143_enabled": True}, "matrix_rtc": synapse["matrix_rtc"],
               "update_existing_module": {"module": GROUP, "config": {"conference": relay["config"]["conference"]}}}
    if monthly:
        from call_months import CAPS
        cap = CAPS["conference"]
        if limits.setdefault("approved_bytes", cap) > cap:
            raise ValueError("Use at most the monthly conference ceiling.")
    report = resources(**limits)
    with TemporaryDirectory(dir=destination.parent) as scratch:
        path = Path(scratch)
        write_config(path / "synapse-changes.json", changes)
        write_config(path / "livekit.yaml", media)
        write_config(path / "capacity.json", report)
        atomic_write(path / "Caddyfile", proxy)
        for name, body in units.items():
            atomic_write(path / name, body)
        fsync_tree(path)
        # Exclusive creation also protects against a concurrent operator staging the same path.
        destination.mkdir(mode=0o700)
        for item in path.iterdir():
            item.rename(destination / item.name)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--public", required=True, help="Reviewed Stockholm public IPv4")
    parser.add_argument("--synapse-uid", type=int, required=True, help="Verified numeric Synapse service UID")
    parser.add_argument("--monthly", action="store_true", help="Stage a pinned offline candidate without a grant.")
    parser.add_argument("--seconds", type=int, default=600)
    parser.add_argument("--video-kbps", type=int, default=400)
    parser.add_argument("--remote-videos", type=int, default=1)
    parser.add_argument("--approved-bytes", type=int, default=argparse.SUPPRESS, help="Separate conference allowance for estimation")
    try:
        print(json.dumps(stage(**vars(parser.parse_args())), sort_keys=True))
    except (OSError, ValueError, KeyError, TypeError, Refused, StopIteration):
        parser.error("Conference staging refused. Check the snapshot, addresses, limits and private output path.")
