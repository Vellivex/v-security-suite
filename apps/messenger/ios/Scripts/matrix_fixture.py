#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Disposable Synapse for VxMatrixLoopbackTests. No service configuration or account files."""
import argparse
import http.client
import importlib.metadata
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import time

VERSION = "1.165.0"
HOST = "127.0.0.1"
PORT = 39743
NAME = "ios-fixture.invalid"
stopping = False


def stop(*_):
    global stopping
    stopping = True


def configure(root):
    from signedjson.key import generate_signing_key, write_signing_keys
    signing = root / "signing.key"
    with signing.open("x", encoding="ascii") as handle:
        write_signing_keys(handle, [generate_signing_key("fixture")])
    options = {
        "server_name": NAME,
        "public_baseurl": f"http://{HOST}:{PORT}/",
        "report_stats": False,
        "signing_key_path": str(signing),
        "macaroon_secret_key": secrets.token_hex(32),
        "media_store_path": str(root / "media"),
        "database": {"name": "sqlite3", "args": {"database": str(root / "synapse.db")}},
        "listeners": [{
            "port": PORT, "type": "http", "tls": False, "bind_addresses": [HOST],
            "x_forwarded": False, "resources": [{"names": ["client"], "compress": False}],
        }],
        "enable_registration": True,
        "enable_registration_without_verification": True,
        "allow_guest_access": False,
        "rc_registration": {"per_second": 4, "burst_count": 10},
        "federation_domain_whitelist": [],
        "trusted_key_servers": [],
        "allow_public_rooms_without_auth": False,
        "encryption_enabled_by_default_for_room_type": "all",
        "url_preview_enabled": False,
        "push": {"enabled": False},
    }
    config = root / "homeserver.yaml"
    config.write_text(json.dumps(options), encoding="ascii")
    return config


def request(path, body=None):
    client = http.client.HTTPConnection(HOST, PORT, timeout=5)
    try:
        client.request("POST" if body is not None else "GET", "/_matrix/client/" + path,
                       json.dumps(body) if body is not None else None,
                       {"Content-Type": "application/json"})
        response = client.getresponse()
        return response.status, json.loads(response.read(131072))
    finally:
        client.close()


def smoke():
    for _ in range(2):
        username = "sim" + secrets.token_hex(16)
        status, payload = request("v3/register", {
            "username": username, "password": secrets.token_hex(32), "auth": {"type": "m.login.dummy"},
        })
        if (status != 200 or payload.get("user_id") != f"@{username}:{NAME}"
                or not payload.get("device_id") or not payload.get("access_token")):
            raise SystemExit(f"Disposable registration failed (HTTP {status})")
    print("PASS two disposable registrations", flush=True)


def run(root, check):
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind((HOST, PORT))
    config = configure(root)
    env = {"HOME": str(root), "TMPDIR": str(root), "PATH": os.defpath, "NO_PROXY": "*"}
    with (root / "synapse.log").open("xb") as log:
        child = subprocess.Popen(
            [sys.executable, "-IB", "-m", "synapse.app.homeserver", "--config-path", str(config)],
            stdin=subprocess.DEVNULL, stdout=log, stderr=log, cwd=root, env=env,
        )
        try:
            deadline = time.monotonic() + 180
            while not stopping and child.poll() is None and time.monotonic() < deadline:
                try:
                    status, data = request("versions")
                    if status == 200 and data.get("versions") and child.poll() is None:
                        break
                except (OSError, http.client.HTTPException, ValueError):
                    pass
                time.sleep(0.2)
            else:
                if stopping:
                    return
                if child.poll() is not None:
                    raise SystemExit(f"Disposable Synapse stopped before startup (exit {child.returncode})")
                raise SystemExit("Disposable Synapse timed out during startup")
            if check:
                smoke()
                return
            print("READY", flush=True)
            while not stopping:
                if child.poll() is not None:
                    raise SystemExit("Disposable Synapse exited unexpectedly")
                time.sleep(0.25)
        finally:
            if child.poll() is None:
                child.terminate()
            try:
                child.wait(timeout=12)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--smoke", action="store_true", help="Register two disposable users and exit")
    args = parser.parse_args()
    if sys.prefix == sys.base_prefix or importlib.metadata.version("matrix-synapse") != VERSION:
        raise SystemExit(f"Run in a venv with matrix-synapse=={VERSION}")
    os.umask(0o077)
    signal.signal(signal.SIGINT, stop)
    signal.signal(signal.SIGTERM, stop)
    with tempfile.TemporaryDirectory(prefix="vx-simulator-") as isolated:
        run(Path(isolated), args.smoke)
