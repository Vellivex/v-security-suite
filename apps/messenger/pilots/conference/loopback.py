# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare an isolated local MatrixRTC SFU. All sockets and ICE candidates stay on loopback."""
import argparse
import json
import os
from pathlib import Path
import secrets


def prepare(state, signal_port=7880, tcp_port=0, udp_port=7882, service_url="https://localhost:8448",
            sfu_url="wss://localhost:8449", *, volatile_membership=False):
    if type(volatile_membership) is not bool:
        raise ValueError("volatile_membership must be a boolean")
    if tcp_port:
        raise ValueError("LiveKit 1.13 binds ICE TCP on all interfaces. Use UDP for the loopback fixture.")
    state = Path(state).resolve()
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    if state.stat().st_mode & 0o077:
        raise ValueError("Use a private directory with mode 0700")
    # Each isolated test owns a new directory, so old running processes never have their key rotated.
    key, secret = secrets.token_urlsafe(18), secrets.token_urlsafe(36)
    def put(name, value):
        with open(state / name, "x", opener=lambda path, flags: os.open(path, flags, 0o600)) as output:
            output.write(value)
    put("api-key", key)
    put("api-secret", secret)
    config = {"port": signal_port, "bind_addresses": ["127.0.0.1"], "keys": {key: secret},
              "rtc": {"node_ip": "127.0.0.1", "use_external_ip": False, "enable_loopback_candidate": True,
                      # LiveKit sends public STUN to clients when this list is absent or empty.
                      "stun_servers": ["localhost:3478"],
                      "tcp_port": tcp_port, "udp_port": udp_port, "ips": {"includes": ["127.0.0.1/32"]}},
              "turn": {"enabled": False}, "room": {"auto_create": False, "max_participants": 20},
              "logging": {"level": "error"}}
    put("livekit.yaml", json.dumps(config))
    put("conference.json", json.dumps({"control_url": f"http://127.0.0.1:{signal_port}",
          "service_url": service_url, "sfu_url": sfu_url, "key_file": str(state / "api-key"),
          "secret_file": str(state / "api-secret"), "volatile_membership": volatile_membership}))
    return state / "conference.json"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("state", type=Path)
    parser.add_argument("--port", type=int, default=7880)
    parser.add_argument("--tcp-port", type=int, choices=[0], default=0)
    parser.add_argument("--udp-port", type=int, default=7882)
    parser.add_argument("--volatile-membership", action="store_true",
                        help="Derive conference membership from active devices and refuse room call records")
    args = parser.parse_args()
    prepare(args.state, args.port, args.tcp_port, args.udp_port, volatile_membership=args.volatile_membership)
