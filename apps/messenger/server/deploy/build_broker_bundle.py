#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build the self-contained broker update from one local Git commit."""

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tarfile

ROOT = "apps/messenger/server"
BASELINE = {
    "vellivex_email_auth.py": "97894f19714c9d7df18c0dbadec8ffc204ff6261bb1cbde34c260ef5348b634c",
    "vellivex_email_state.py": "a395870b1e9876a89a79a14b4b559b2bcca1b7569c3e253aa56532242c481d01",
    "vellivex_erasure.py": None,
    "deploy/manage.py": "5393c2e805703a04b8c77a3f877d8f51faaef7a4c734ce1a782378b8edbacd2f",
}


ALPHA15_BASELINE = {
    'vellivex_email_auth.py': "cc84d367b9a819c4929747a06c90d6d66d0afdd72f66da79d30b822a6e0236ee",
    'vellivex_email_state.py': "30329d340f9eb4cab78c2ffc5c3efa3e6da31042bc6ad73746ff06a0be4c7d79",
    'vellivex_erasure.py': "ae91d31755436c32740997a9dc8a2c6cb460f8517bbbc62cabd7044290fda665",
    'deploy/manage.py': "c3a6970a98e5a83ac42c8ee7d92b4ae0f759cb76325f099bc38ecb423d3790fe",
    "vellivex_calls.py": None,
    "vellivex_hardened.py": None,
    "vellivex_media_budget.py": None,
    "deploy/hardened_billing.py": None,
}


def git(*args):
    return subprocess.check_output(["git", *args])


def sha(data):
    return hashlib.sha256(data).hexdigest()


def build(revision, output):
    if output.exists():
        raise ValueError("Choose a new output path")
    commit = git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
    payload = {}
    pins = {}
    alpha = 15 if subprocess.run(["git", "cat-file", "-e", commit + ":" + ROOT + "/vellivex_hardened.py"],
                                 stderr=subprocess.DEVNULL).returncode == 0 else 14
    baseline = dict(ALPHA15_BASELINE if alpha == 15 else BASELINE)
    if subprocess.run(["git", "cat-file", "-e", commit + ":" + ROOT + "/vellivex_hardened_pilot.py"],
                      stderr=subprocess.DEVNULL).returncode == 0:
        baseline.update({"vellivex_hardened_pilot.py": None, "deploy/hardened_pilot.py": None})
    for name, old in baseline.items():
        source = git("show", commit + ":" + ROOT + "/" + name)
        compile(source, name, "exec")
        payload["payload/" + name] = source
        pins[name] = {"before": old, "after": sha(source)}
    payload["manifest.json"] = (
        json.dumps({"revision": commit, "files": pins}, sort_keys=True, indent=2) + "\n"
    ).encode()
    for source, target in [
        ("release_broker.py", "release_broker.py"),
        (f"ALPHA{alpha}-BROKER-ROLLOUT.md", "README.md"),
    ]:
        payload[target] = git("show", commit + ":" + ROOT + "/deploy/" + source)
    if alpha == 15:
        payload["HARDENED-BILLING.md"] = git("show", commit + ":" + ROOT + "/deploy/HARDENED-BILLING.md")
    payload["SHA256SUMS"] = "".join(
        sha(v) + "  " + k + "\n" for k, v in sorted(payload.items())
    ).encode()
    stream = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=stream, mtime=0) as compressed:
        with tarfile.open(
            fileobj=compressed, mode="w", format=tarfile.USTAR_FORMAT
        ) as tar:
            for path, data in sorted(payload.items()):
                info = tarfile.TarInfo(f"alpha{alpha}-broker/" + path)
                info.size = len(data)
                info.mode = 0o644
                info.uid = info.gid = info.mtime = 0
                tar.addfile(info, io.BytesIO(data))
    data = stream.getvalue()
    with output.open("xb") as f:
        f.write(data)
    return commit, sha(data), len(data)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("commit")
    p.add_argument("output", type=Path)
    args = p.parse_args()
    commit, digest, size = build(args.commit, args.output)
    print(f"{digest}  {args.output}  ({size} bytes, commit {commit})")
