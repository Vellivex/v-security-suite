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


# Previous reviewed Stockholm pilot (ddb6070) with either original or repaired direct calls (9190b8d).
ALPHA21_BASELINE = {
    "vellivex_calls.py": ['35c9fe209210802d053b9ebee7f3f577163e2e224107a74c621b6bd9a14a679c', '97f1fb299018d7fcc60de2e2bcb11d5aaf08937f7271568e94cc017b82475159'],
    "vellivex_email_auth.py": ['eadbcf3b029b5d4921ae5216e5fd5512b8c0735c1ab6203914dd107423ed6cf1'],
    "vellivex_email_state.py": ['30329d340f9eb4cab78c2ffc5c3efa3e6da31042bc6ad73746ff06a0be4c7d79'],
    "vellivex_erasure.py": ['ec6e0799403bde1cdb28ca92a16c64ead9767719cce6ef0907926c302f544ba3'],
    "vellivex_hardened.py": ['634ba389ac13e4d143e82338e1a53491e2d1abaff66d1796bf9aaaab887ec210'],
    "vellivex_hardened_pilot.py": ['c703cf63dddda0d169e7beb5d0e07e06eeac449042a2b5b517546da8b09656f8'],
    "vellivex_media_budget.py": ['a0cd5421c55f1ef3bfaab73601d2e7f8a12819cd24cfdc95c32c61140a3e63c3'],
    "vellivex_group_calls.py": [None],
    "vellivex_tools_sso.py": [None],
    "deploy/manage.py": ['f8ea90661fa2d0876742603e0b1692973595ca18832a78ba99e5d24c8ff44797'],
    "deploy/hardened_billing.py": ['102b617ec0db81484179d6b10c5432b5e1276599e825390d822385685ae2fa24'],
    "deploy/hardened_pilot.py": ['fef148c1b50ae72a7cc6745b5b49ae753d92dc08d9a0ef6b82d5536ae83131d9'],
}


# The previously deployed Alpha21 server (d5a916d).
BILLING_BASELINE = {
    "vellivex_group_calls.py": ["bea7f02ec40112390e1c8fd049691d0f5942358595340dae48471db49d159545"],
    "vellivex_hardened.py": ["634ba389ac13e4d143e82338e1a53491e2d1abaff66d1796bf9aaaab887ec210"],
    "vellivex_stripe_api.py": [None],
    "vellivex_stripe_events.py": [None],
    "deploy/manage.py": ["0f766049f57c4ad7a73ab160a485553a1a9a90fcbdf7ad37c3fc96ac49910e09"],
    "deploy/hardened_billing.py": ["102b617ec0db81484179d6b10c5432b5e1276599e825390d822385685ae2fa24"],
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
    if subprocess.run(["git", "cat-file", "-e", commit + ":" + ROOT + "/deploy/release_alpha21.py"],
                      stderr=subprocess.DEVNULL).returncode == 0:
        alpha, baseline = 21, ALPHA21_BASELINE
    billing = subprocess.run([
        "git", "cat-file", "-e", commit + ":" + ROOT + "/vellivex_stripe_events.py"
    ], stderr=subprocess.DEVNULL).returncode == 0
    if billing:
        baseline = BILLING_BASELINE
    for name, old in baseline.items():
        source = git("show", commit + ":" + ROOT + "/" + name)
        compile(source, name, "exec")
        payload["payload/" + name] = source
        pins[name] = {"before": old, "after": sha(source)}
    record = {"revision": commit, "files": pins}
    if billing:
        record["profile"] = "billing"
        payload["release_stripe_followup.py"] = git("show", commit + ":" + ROOT + "/deploy/release_stripe_followup.py")
    if alpha == 21:
        issuer = git("show", commit + ":apps/messenger/android/app/src/main/assets/messenger-hardened-issuer.spki.b64")
        payload["issuer.spki.b64"] = issuer
        record["issuer_sha256"] = sha(issuer)
        payload["release_alpha21.py"] = git("show", commit + ":" + ROOT + "/deploy/release_alpha21.py")
        payload["HARDENED-FREE-UPGRADES.md"] = git("show", commit + ":" + ROOT + "/deploy/HARDENED-FREE-UPGRADES.md")
    payload["manifest.json"] = (json.dumps(record, sort_keys=True, indent=2) + "\n").encode()
    for source, target in [
        ("release_broker.py", "release_broker.py"),
        ("ALPHA21-BILLING-ROLLOUT.md" if billing else f"ALPHA{alpha}-BROKER-ROLLOUT.md", "README.md"),
    ]:
        payload[target] = git("show", commit + ":" + ROOT + "/deploy/" + source)
    if alpha == 15 or billing:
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
                directory = "alpha21-billing" if billing else f"alpha{alpha}-broker"
                info = tarfile.TarInfo(directory + "/" + path)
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
