# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the staged candidates against pinned executables. No listener is started."""
import argparse
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import subprocess

PIN = "85a58024d9b36542712514e0e926c0adb74f6182bcb19a664b9d9eb98ad01b52"


def require(ok):
    if not ok:
        raise ValueError("Conference dependency or candidate check failed.")


def verify(directory, executable, caddy):
    from livekit import api
    import aiohttp
    require(importlib.metadata.version("livekit-api") == "1.2.3" and api.LiveKitAPI and aiohttp.UnixConnector)
    require(importlib.metadata.version("matrix-synapse") == "1.165.0")
    require(executable.is_file() and not executable.is_symlink() and not executable.stat().st_mode & 0o022)
    with executable.open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == PIN)
    # Ignore inherited service URLs, API keys and provider overrides.
    env = {"PATH": os.defpath}
    def run(*args):
        return subprocess.check_output(args, env=env, text=True, timeout=20, stderr=subprocess.DEVNULL)

    require(run(executable, "--version").strip() == "livekit-server version 1.13.11")
    ports = run(executable, "--config", directory / "livekit.yaml", "ports").splitlines()
    require(len(ports) == 4 and ports[0] == "TCP Ports" and ports[1].startswith("7880 - HTTP")
            and ports[2] == "UDP Ports" and "7882" in ports[3] and "ICE/UDP" in ports[3])
    require(run(caddy, "version").split()[0] == "v2.11.9")
    run(caddy, "validate", "--adapter", "caddyfile", "--config", directory / "Caddyfile")
    media = json.loads((directory / "livekit.yaml").read_text())
    delta = json.loads((directory / "synapse-changes.json").read_text())
    config = delta["update_existing_module"]["config"]["conference"]
    require(media["bind_addresses"] == ["127.0.0.1"] and media["turn"]["enabled"] is False
            and media["room"] == {"auto_create": False, "max_participants": 20}
            and config["max_rooms"] == 1 and config["volatile_membership"] is True
            and config["control_socket"] == "/run/vellivex-sfu/control.sock")
    return {"pinned_media": True, "caddy_valid": True, "python_api": True, "activation_enabled": False}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("directory", "executable", "caddy"):
        parser.add_argument(arg, type=Path)
    try:
        print(json.dumps(verify(**vars(parser.parse_args()))))
    except (OSError, KeyError, ValueError, ImportError, subprocess.SubprocessError):
        parser.error("A dependency or candidate check failed. Keep the conference closed.")
