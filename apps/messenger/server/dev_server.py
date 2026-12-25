# SPDX-License-Identifier: GPL-3.0-or-later
"""Run an isolated loopback homeserver and optional synthetic test mailbox."""

import argparse
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
import threading
import time

from vellivex_email_state import CHALLENGE_PATTERN


def private_file(path: Path) -> str:
    if not path.exists():
        with path.open("x", encoding="utf-8") as output:
            output.write(secrets.token_hex(32) + "\n")
    if path.is_symlink() or path.stat().st_mode & 0o077:
        raise SystemExit(f"Expected a private local file at {path}")
    return path.read_text(encoding="utf-8").strip()


def configure(state: Path, port: int, group_calls=False, conference=None, ultra_erasure_accounts=(), profile_fixture=False) -> Path:
    private_file(state / "otp-secret")
    private_file(state / "identity-secret")
    config = {
        "server_name": "vellivex-dev.local",
        "public_baseurl": f"http://127.0.0.1:{port}/",
        "report_stats": False,
        # Online activity and pre-join profile disclosure are unnecessary for Messenger.
        "presence": {"enabled": False},
        "user_ips_max_age": "1d",
        "require_auth_for_profile_requests": True,
        "allow_profile_lookup_over_federation": False,
        "include_profile_data_on_invite": False,
        "signing_key_path": str(state / "homeserver.signing.key"),
        "macaroon_secret_key": private_file(state / "synapse-macaroon-secret"),
        "media_store_path": str(state / "media"),
        "max_upload_size": "12M",
        "rc_invites": {"per_room": {"per_second": 0.3, "burst_count": 99}},
        "database": {"name": "sqlite3", "args": {"database": str(state / "homeserver.sqlite")}},
        "listeners": [{
            "port": port,
            "type": "http",
            "tls": False,
            "bind_addresses": ["127.0.0.1"],
            "x_forwarded": False,
            "resources": [{"names": ["client"]}],
        }],
        "enable_registration": False,
        "allow_guest_access": False,
        "password_config": {"enabled": False},
        # The isolated suite signs several synthetic users in from one loopback address.
        # Keep this extra burst capacity out of the private deployment configuration.
        "rc_login": {"address": {"per_second": 0.003, "burst_count": 20}},
        "trusted_key_servers": [],
        "federation_domain_whitelist": [],
        "modules": [{
            "module": "vellivex_email_auth.EmailCodeModule",
            "config": {
                "mode": "dev",
                "ultra_erasure_test_accounts": list(ultra_erasure_accounts),
                "database": str(state / "email.sqlite"),
                "otp_secret_file": str(state / "otp-secret"),
                "identity_secret_file": str(state / "identity-secret"),
                "mailbox": str(state / "mail"),
                "ip_hour_limit": 200,
                "day_limit": 200,
            },
        }, {"module": "vellivex_group_capacity.MessengerGroupCapacity", "config": {}}],
    }
    if profile_fixture:
        config["modules"][0]["config"]["profile_replacement_test_accounts"] = ["rotate@example.test"]
    if conference:
        config["experimental_features"] = {"msc4143_enabled": True}
        config["matrix_rtc"] = {"transports": [{"type": "livekit", "url": conference["sfu_url"]}]}
        config["max_event_delay_duration"] = "1d"
    if group_calls or conference:
        group_config = {"conference": conference} if conference else {}
        config["modules"].append({"module": "vellivex_group_calls.GroupCallRelay", "config": group_config})
    path = state / "homeserver.yaml"
    with path.open("w", encoding="utf-8") as output:
        json.dump(config, output, indent=2)
        output.write("\n")
    return path


def mailbox_handler(directory: Path, key: str):
    expected = ("Bearer " + key).encode("ascii")

    class MailboxHandler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_GET(self):
            self.connection.settimeout(3)
            supplied = self.headers.get("Authorization", "").encode("utf-8")
            if not hmac.compare_digest(supplied, expected):
                self.send_error(403)
                return
            if self.path == "/":
                # UI tests can identify a message without inspecting the app's private state.
                ids = sorted(path.stem for path in directory.glob("*.json") if CHALLENGE_PATTERN.fullmatch(path.stem))
                data = json.dumps({"challenge_ids": ids}).encode()
            else:
                challenge = self.path.removeprefix("/")
                if not CHALLENGE_PATTERN.fullmatch(challenge):
                    self.send_error(404)
                    return
                try:
                    data = (directory / (challenge + ".json")).read_bytes()
                    if json.loads(data)["expires_at"] <= time.time():
                        self.send_error(404)
                        return
                except (OSError, ValueError, KeyError):
                    self.send_error(404)
                    return
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    return MailboxHandler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    parser.add_argument("--port", type=int, default=8008)
    parser.add_argument("--mailbox-port", type=int)
    parser.add_argument("--group-call-pilot", action="store_true", help="Enable the isolated three-person call pilot")
    parser.add_argument("--conference-config", type=Path, help="Isolated local MatrixRTC SFU configuration")
    parser.add_argument("--ultra-erasure-test-account", action="append", default=[], metavar="EMAIL",
                        help="Enable the upload erasure preview for a disposable @example.test account")
    parser.add_argument("--profile-device-fixture", action="store_true",
                        help="Allow only rotate@example.test to replace a profile in a new local fixture")
    args = parser.parse_args()
    os.umask(0o077)
    state = args.state_dir.resolve()
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    if state.stat().st_mode & 0o077:
        raise SystemExit("The local state directory must have mode 0700")
    conference = json.loads(args.conference_config.read_text()) if args.conference_config else None
    if args.profile_device_fixture and (any(state.iterdir()) or conference or args.group_call_pilot):
        raise SystemExit("Profile checks require a dedicated empty local fixture")
    config_path = configure(state, args.port, args.group_call_pilot, conference,
                            args.ultra_erasure_test_account, args.profile_device_fixture)
    env = dict(os.environ, PYTHONPATH=str(Path(__file__).resolve().parent))
    if (state / "email.sqlite").exists():
        subprocess.run([sys.executable, "-m", "vellivex_restore", "--config-path", str(config_path)],
                       cwd=state, env=env, check=True)
    print(f"Vellivex test homeserver: http://127.0.0.1:{args.port}", flush=True)
    server = None
    if args.mailbox_port is not None:
        key = private_file(state / "mailbox-key")
        server = ThreadingHTTPServer(
            ("127.0.0.1", args.mailbox_port), mailbox_handler(state / "mail", key)
        )
        threading.Thread(target=server.serve_forever, daemon=True).start()
        print(f"Synthetic mailbox token stored at {state / 'mailbox-key'}", flush=True)

    command = [sys.executable, "-m", "synapse.app.homeserver", "--config-path", str(config_path)]
    process = subprocess.Popen(command, cwd=state, env=env)
    signal.signal(signal.SIGTERM, lambda *_: process.terminate())
    try:
        return process.wait()
    except KeyboardInterrupt:
        process.terminate()
        process.wait(timeout=15)
        return 130
    finally:
        if server is not None:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
