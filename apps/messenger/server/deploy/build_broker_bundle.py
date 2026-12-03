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
    for name, old in BASELINE.items():
        source = git("show", commit + ":" + ROOT + "/" + name)
        compile(source, name, "exec")
        payload["payload/" + name] = source
        pins[name] = {"before": old, "after": sha(source)}
    payload["manifest.json"] = (
        json.dumps({"revision": commit, "files": pins}, sort_keys=True, indent=2) + "\n"
    ).encode()
    for source, target in [
        ("release_broker.py", "release_broker.py"),
        ("ALPHA14-BROKER-ROLLOUT.md", "README.md"),
    ]:
        payload[target] = git("show", commit + ":" + ROOT + "/deploy/" + source)
    payload["SHA256SUMS"] = "".join(
        sha(v) + "  " + k + "\n" for k, v in sorted(payload.items())
    ).encode()
    stream = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=stream, mtime=0) as compressed:
        with tarfile.open(
            fileobj=compressed, mode="w", format=tarfile.USTAR_FORMAT
        ) as tar:
            for path, data in sorted(payload.items()):
                info = tarfile.TarInfo("alpha14-broker/" + path)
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
