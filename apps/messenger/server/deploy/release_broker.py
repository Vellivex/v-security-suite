#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Operate the reviewed Vellivex Messenger broker update as the service owner."""

import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = Path(__file__).resolve().parent
SOURCE = Path("/opt/vellivex/v-security-suite/apps/messenger/server")
STATE = Path("/srv/vellivex-messenger")
BACKUPS = Path("/srv/vellivex-messenger-backups")
DOMAIN = "messenger.vellivex.com"
PREVIOUS = STATE / "alpha15-broker-rollback"
PROXY = STATE / "Caddyfile"
NAMES = {
    "vellivex_email_auth.py",
    "vellivex_email_state.py",
    "vellivex_erasure.py",
    "deploy/manage.py",
    "vellivex_hardened.py",
    "vellivex_calls.py",
    "vellivex_media_budget.py",
    "deploy/hardened_billing.py",
    "vellivex_hardened_pilot.py",
    "deploy/hardened_pilot.py",
}
PREFIX = "/_synapse/client/vellivex/"
OLD_ROUTES = ["/_matrix/client/*", "/_matrix/media/*"] + [
    PREFIX + name for name in ("email/request", "email/verify", "erasure/request", "erasure/confirm",
                               "erasure/status", "erasure/execute")]
NEW_ROUTES = [PREFIX + name for name in ("hardened/status", "hardened/checkout", "hardened/portal",
                                          "call/create", "call/send", "call/poll", "call/end")]


def fail(message):
    raise RuntimeError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def write_private(path, data, mode=0o600):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        temporary = Path(out.name)
        try:
            out.write(data)
            os.fchmod(out.fileno(), mode)
            out.flush()
            os.fsync(out.fileno())
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
    try:
        os.replace(temporary, path)
        fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    finally:
        temporary.unlink(missing_ok=True)


def load_manager():
    path = SOURCE / "deploy/manage.py"
    spec = importlib.util.spec_from_file_location("vellivex_deploy_operator_api", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def source_hash(path):
    if path.is_symlink() or (path.exists() and not path.is_file()):
        fail("Unexpected file type: " + str(path))
    return digest(path.read_bytes()) if path.exists() else None


def validate_tree(manifest, expected):
    if set(manifest["files"]) != NAMES:
        fail("Package inventory mismatch")
    for name, pins in manifest["files"].items():
        if (
            source_hash(BASE / "payload" / name) != pins["after"]
            or source_hash(SOURCE / name) != pins[expected]
        ):
            fail("Reviewed bytes differ: " + name)


def updated_proxy(old):
    rows = old.decode().splitlines(keepends=True)
    hits = [
        i
        for i, row in enumerate(rows)
        if row.lstrip().startswith("@matrix path ") and row.rstrip().endswith(OLD_ROUTES[-1])
    ]
    if len(hits) != 1 or any(path in old.decode() for path in NEW_ROUTES):
        fail("Live route block needs review")
    i = hits[0]
    if rows[i].split()[2:] != OLD_ROUTES:
        fail("The existing permitted paths differ from the reviewed deployment")
    ending = "\r\n" if rows[i].endswith("\r\n") else "\n"
    rows[i] = (
        rows[i].rstrip("\r\n")
        + " "
        + " ".join(NEW_ROUTES)
        + ending
    )
    return "".join(rows).encode()


def require_archive(path):
    if (
        not path
        or path.is_symlink()
        or path.resolve().parent != BACKUPS
        or not path.is_file()
    ):
        fail(
            "Select the fresh archive produced by the installed off-host backup service"
        )
    marker = path.with_name(path.name + ".verified")
    if marker.is_symlink() or not marker.is_file():
        fail("Missing verified S3 receipt")
    with path.open("rb") as handle:
        sha = hashlib.file_digest(handle, "sha256").digest()
    if (
        marker.read_text().strip() != base64.b64encode(sha).decode()
        or path.stat().st_size == 0
    ):
        fail("Local archive differs from its verified S3 checksum")
    print("Verified encrypted backup receipt and local bytes:", path.name)


def probe(expect_pilot):
    origin = "https://" + DOMAIN
    headers = {
        "User-Agent": "VellivexMessenger-Operator/1.0",
        "Accept": "application/json",
    }
    versions = Request(origin + "/_matrix/client/versions", headers=headers)
    with urlopen(versions, timeout=15) as response:
        if response.status != 200 or not json.load(response).get("versions"):
            fail("Public Matrix versions response differs")
    for endpoint, required in (("erasure/status", True), ("hardened/status", expect_pilot),
                               ("call/poll", expect_pilot)):
        req = Request(origin + PREFIX + endpoint, data=b'{"id":"AAAAAAAAAAAAAAAAAAAAAA","after":0}'
                      if endpoint == "call/poll" else b"{}",
                      headers={**headers, "Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=15) as res:
                status, body = res.status, res.read(2048)
        except HTTPError as exc:
            status, body = exc.code, exc.read(2048)
        if required:
            if status != 401 or json.loads(body).get("errcode") != "M_MISSING_TOKEN":
                fail("Unexpected unauthenticated response for " + endpoint)
        elif status != 404:
            fail("Unexpected existing ingress for " + endpoint)
    print("Public Matrix protocol and expected access controls passed")


def wait_probe(expect):
    for _ in range(8):
        try:
            probe(expect)
            return
        except Exception as error:
            last = error
            time.sleep(2)
    raise RuntimeError("Public protocol health check failed") from last


def proxy_replace(stack, content):
    stack.compose(
        "exec",
        "-T",
        "proxy",
        "caddy",
        "validate",
        "--config",
        "-",
        "--adapter",
        "caddyfile",
        input=content,
        stdout=subprocess.DEVNULL,
    )
    write_private(PROXY, content)
    # The Caddyfile is a single-file bind mount, so refresh the mount as well as Caddy.
    stack.compose("up", "-d", "--no-deps", "--force-recreate", "--wait", "proxy")


def stop_broker(stack):
    stack.compose("stop", "-t", "30", "synapse")
    if stack.service_states("synapse") - {"created", "exited", "dead"}:
        fail("Synapse did not stop")


def start_broker(stack):
    stack.compose("up", "-d", "--no-deps", "--wait", "synapse")


def snapshot_and_marker(manifest, proxy):
    if PREVIOUS.exists():
        fail("Release snapshot already exists; inspect status before resuming")
    with tempfile.TemporaryDirectory(dir=STATE) as temp:
        snapshot = Path(temp) / "saved"
        snapshot.mkdir(mode=0o700)
        for name, pins in manifest["files"].items():
            if pins["before"] is not None:
                (snapshot / name).parent.mkdir(parents=True, exist_ok=True)
                original = SOURCE / name
                write_private(
                    snapshot / name,
                    original.read_bytes(),
                    stat.S_IMODE(original.stat().st_mode),
                )
                if source_hash(snapshot / name) != pins["before"]:
                    fail("Prior module changed during capture")
        write_private(snapshot / "Caddyfile", proxy)
        write_private(
            snapshot / "manifest.json", json.dumps(manifest, sort_keys=True).encode()
        )
        write_private(snapshot / "phase", b"preparing\n")
        os.rename(snapshot, PREVIOUS)
        directory = os.open(STATE, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    return PREVIOUS / "phase"


def restore_original_files(manifest):
    for name, pins in manifest["files"].items():
        target = SOURCE / name
        observed = source_hash(target)
        if observed not in (pins["before"], pins["after"]):
            fail("Unexpected file drift: " + name)
        if pins["before"] is None:
            if observed is not None:
                target.unlink()
        else:
            saved = PREVIOUS / name
            if source_hash(saved) != pins["before"]:
                fail("Prior file checksum mismatch: " + name)
            write_private(
                target, saved.read_bytes(), stat.S_IMODE(saved.stat().st_mode)
            )


def install(stack, manifest, backup):
    validate_tree(manifest, "before")
    require_archive(backup)
    probe(False)
    old = PROXY.read_bytes()
    new = updated_proxy(old)
    stack.compose(
        "exec",
        "-T",
        "proxy",
        "caddy",
        "validate",
        "--config",
        "-",
        "--adapter",
        "caddyfile",
        input=new,
        stdout=subprocess.DEVNULL,
    )
    phase = snapshot_and_marker(manifest, old)
    try:
        stop_broker(stack)
        for name, pins in manifest["files"].items():
            target = SOURCE / name
            mode = stat.S_IMODE(target.stat().st_mode) if target.exists() else 0o644
            write_private(target, (BASE / "payload" / name).read_bytes(), mode)
        validate_tree(manifest, "after")
        start_broker(stack)
    except BaseException:
        stop_broker(stack)
        restore_original_files(manifest)
        start_broker(stack)
        write_private(phase, b"rolled-back-before-opening\n")
        raise
    # Retain new ledger state after the routes have been exposed.
    write_private(phase, b"opening\n")
    try:
        proxy_replace(stack, new)
        wait_probe(True)
    except BaseException:
        proxy_replace(stack, old)
        write_private(phase, b"ingress-closed\n")
        raise
    write_private(phase, b"open\n")
    print("Broker release installed and public owner-status protocol verified")


def rollback(stack, manifest):
    marker = PREVIOUS / "phase"
    if json.loads((PREVIOUS / "manifest.json").read_text()) != manifest:
        fail("This package differs from the recorded rollout")
    phase = marker.read_text().strip()
    old = (PREVIOUS / "Caddyfile").read_bytes()
    if PROXY.read_bytes() not in (old, updated_proxy(old)):
        fail("Current proxy configuration has changed")
    if phase == "preparing":
        if PROXY.read_bytes() != old:
            fail("Ingress may have opened. Review before restoring original files")
        stop_broker(stack)
        restore_original_files(manifest)
        start_broker(stack)
        write_private(marker, b"rolled-back-before-opening\n")
    elif phase in ("opening", "open", "ingress-closed"):
        validate_tree(manifest, "after")
        proxy_replace(stack, old)
        write_private(marker, b"ingress-closed\n")
    elif phase != "rolled-back-before-opening":
        fail("Invalid release phase")
    wait_probe(False)
    print("Earlier ingress restored; persisted user and budget records retained")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "action", choices=["preflight", "install", "status", "rollback"]
    )
    parser.add_argument("--verified-archive", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    if os.getuid() == 0 or not STATE.is_dir() or STATE.stat().st_uid != os.getuid():
        fail("Run as the existing Messenger service owner")
    manifest = json.loads((BASE / "manifest.json").read_text())
    manager_pin = manifest["files"]["deploy/manage.py"]
    if source_hash(SOURCE / "deploy/manage.py") not in manager_pin.values():
        fail("Unexpected installed deployment manager")
    manager = load_manager()
    stack = manager.Stack(STATE)
    if stack.meta["domain"] != DOMAIN or stack.meta["mode"] != "tunnel":
        fail("Deployment identity mismatch")
    with manager.locked(STATE):
        if args.action == "preflight":
            validate_tree(manifest, "before")
            if PREVIOUS.exists():
                fail("A release snapshot already exists. Inspect status first")
            updated_proxy(PROXY.read_bytes())
            stack.compose("config", "--quiet")
            stack.compose(
                "exec",
                "-T",
                "synapse",
                "python",
                "-c",
                "import synapse; assert synapse.__version__=='1.165.0'",
            )
            probe(False)
            print(
                "Existing source, ingress, deployment ownership and pinned runtime verified"
            )
        elif args.action == "status":
            marker = PREVIOUS / "phase"
            phase = marker.read_text().strip() if marker.is_file() else "original"
            print("Recorded phase:", phase)
            for name in ["synapse", "database", "proxy"]:
                print(name, sorted(stack.service_states(name)))
            probe(phase == "open")
        elif args.action == "install":
            install(stack, manifest, args.verified_archive)
        else:
            rollback(stack, manifest)


if __name__ == "__main__":
    try:
        main()
    except (
        OSError,
        ValueError,
        RuntimeError,
        subprocess.SubprocessError,
        AssertionError,
    ) as e:
        print(
            "Operator check failed:",
            type(e).__name__,
            str(e) if not isinstance(e, subprocess.SubprocessError) else "",
            file=sys.stderr,
        )
        sys.exit(1)
