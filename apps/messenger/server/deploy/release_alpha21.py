# SPDX-License-Identifier: GPL-3.0-or-later
"""Install a reviewed Messenger Alpha21 bundle over the existing Stockholm pilot."""
import argparse
import json
import os
from pathlib import Path
import sqlite3
import stat
import subprocess
import tempfile
import time
from contextlib import closing
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import release_broker as broker

GROUP_MODULE = "vellivex_group_calls.GroupCallRelay"
SSO = "hardened/web-access"
GROUP_ROUTES = tuple("group-call/v1/" + op for op in
                     ("capabilities", "create", "accept", "lease", "send", "poll", "end"))
FILES = ("vellivex_calls.py", "vellivex_email_auth.py", "vellivex_email_state.py", "vellivex_erasure.py",
         "vellivex_hardened.py", "vellivex_hardened_pilot.py", "vellivex_media_budget.py",
         "vellivex_group_calls.py", "vellivex_tools_sso.py", "deploy/manage.py",
         "deploy/hardened_billing.py", "deploy/hardened_pilot.py")
PREVIOUS_NAME = "alpha21-broker-rollback"
WEB_PROBE = {"email": "probe@example.invalid", "flow": "0"*43, "browser": "0"*43,
             "audience": "https://www.vellivex.com", "path": "/apps/mail"}


def settings(original, groups):
    config = json.loads(original)
    if config["server_name"] != broker.DOMAIN or config.get("max_upload_size") not in ("5M", "12M"):
        raise ValueError("Check the homeserver identity and existing upload limit")
    modules = config["modules"]
    email = [m for m in modules if m["module"] == "vellivex_email_auth.EmailCodeModule"]
    if len(email) != 1 or any(m["module"] == GROUP_MODULE for m in modules):
        raise ValueError("Unexpected existing module configuration")
    config["max_upload_size"] = "12M"
    if groups:
        modules.append({"module": GROUP_MODULE, "config": {}})
    return (json.dumps(config, indent=2) + "\n").encode()


def ingress(original, groups):
    previous = [*broker.OLD_ROUTES, *broker.NEW_ROUTES]
    new = [broker.PREFIX + path for path in ((SSO,) + (GROUP_ROUTES if groups else ()))]
    rows = original.decode().splitlines(keepends=True)
    hits = [i for i, row in enumerate(rows) if row.lstrip().startswith("@matrix path ")]
    if len(hits) != 1 or rows[hits[0]].split()[2:] != previous:
        raise ValueError("Ingress differs from the reviewed pilot route set")
    if any(x in original.decode() for x in new):
        raise ValueError("New private paths already occur elsewhere in ingress")
    i = hits[0]
    ending = "\r\n" if rows[i].endswith("\r\n") else "\n"
    rows[i] = rows[i].rstrip("\r\n") + " " + " ".join(new) + ending
    return "".join(rows).encode()


def probe(enabled, groups):
    broker.probe(True)
    for route in (SSO, *GROUP_ROUTES):
        required = enabled and (route == SSO or groups)
        request = Request("https://" + broker.DOMAIN + broker.PREFIX + route,
                          data=json.dumps(WEB_PROBE if route == SSO else {}).encode(),
                          headers={"Content-Type": "application/json", "Accept": "application/json",
                                   "User-Agent": "VellivexMessenger-Operator/1.0"})
        try:
            with urlopen(request, timeout=15) as response:
                code, body = response.status, response.read(2048)
        except HTTPError as error:
            code, body = error.code, error.read(2048)
        if required:
            if code != 401 or json.loads(body).get("errcode") != "M_MISSING_TOKEN":
                raise ValueError("Missing authentication boundary on " + route)
        elif code != 404:
            raise ValueError("Unexpected ingress for " + route)


class Alpha21Profile:
    names = FILES
    saved_name = PREVIOUS_NAME

    def configuration(self, original, groups):
        return settings(original, groups)

    def proxy(self, original, groups):
        return ingress(original, groups)

    def health(self, enabled, groups):
        return probe(enabled, groups)

    def home_matches(self, original, current, groups):
        return self.configuration(original, groups) == current


DEFAULT = Alpha21Profile()


def wait_probe(enabled, groups, profile=DEFAULT):
    for attempt in range(8):
        try:
            return profile.health(enabled, groups)
        except (OSError, ValueError, RuntimeError):
            if attempt == 7:
                raise
            time.sleep(2)


def cohort_counts(data, issuer):
    path = data / "hardened-grandfather.sqlite"
    if path.is_symlink() or not path.is_file():
        raise ValueError("The installed pilot membership ledger is missing")
    with closing(sqlite3.connect(path.as_uri()+"?mode=ro", uri=True)) as db:
        record = db.execute("SELECT original_count,issuer FROM cohort WHERE id=1").fetchone()
        count = db.execute("SELECT count(*) FROM members").fetchone()[0]
        if (not record or record[0] < count or record[1] != issuer.strip() or
                db.execute("PRAGMA quick_check").fetchone() != ("ok",)):
            raise ValueError("Existing pilot membership or Android issuer differs")
        return {"original": record[0], "remaining": count}


def verify_issuer(stack, expected):
    # The container returns only the public key after verifying local file permissions and type.
    script = ("from pathlib import Path; from vellivex_hardened_pilot import pin, signing_key; "
              "print(pin(signing_key(Path('/data'))))")
    checked = stack.compose("exec", "-T", "synapse", "python", "-c", script,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if checked.stdout.decode("ascii").strip() != expected.strip():
        raise ValueError("Current pilot issuer differs from the Android release")


def inspect(bundle, manifest, profile=DEFAULT):
    if set(manifest["files"]) != set(profile.names):
        raise ValueError("Unexpected release inventory")
    before = {}
    for name, entry in manifest["files"].items():
        if broker.source_hash(bundle / "payload" / name) != entry["after"]:
            raise ValueError("Bundle payload differs: " + name)
        observed = broker.source_hash(broker.SOURCE / name)
        if observed not in entry["before"]:
            raise ValueError("Installed pilot source differs: " + name)
        before[name] = {"before": observed, "after": entry["after"]}
    return before


def make_snapshot(saved, files, home, proxy, groups, revision):
    with tempfile.TemporaryDirectory(dir=saved.parent) as tmp:
        stage = Path(tmp) / "prior"
        stage.mkdir(mode=0o700)
        for name, entry in files.items():
            if entry["before"] is not None:
                source = broker.SOURCE / name
                dest = stage / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                broker.write_private(dest, source.read_bytes(), stat.S_IMODE(source.stat().st_mode))
                if broker.source_hash(dest) != entry["before"]:
                    raise ValueError("Installed source changed while being saved")
        broker.write_private(stage / "homeserver.before", home)
        broker.write_private(stage / "Caddyfile", proxy)
        record = {"files": files, "revision": revision, "groups": groups,
                  "homeserver": broker.digest(home), "proxy": broker.digest(proxy)}
        broker.write_private(stage / "manifest.json", json.dumps(record).encode())
        broker.write_private(stage / "phase", b"ready\n")
        stage.rename(saved)
        fd = os.open(saved.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def validate_proxy(stack, content):
    stack.compose("exec", "-T", "proxy", "caddy", "validate", "--config", "-", "--adapter", "caddyfile",
                  input=content, stdout=subprocess.DEVNULL)


def rollback(stack, saved, manifest, profile=DEFAULT):
    rec = json.loads((saved / "manifest.json").read_text())
    if (rec["revision"] != manifest["revision"] or set(rec["files"]) != set(profile.names)
            or any(p["after"] != manifest["files"][n]["after"] or p["before"] not in manifest["files"][n]["before"]
                   for n, p in rec["files"].items())):
        raise ValueError("Rollback snapshot does not match release")
    groups = rec["groups"]
    home, proxy = (saved/"homeserver.before").read_bytes(), (saved/"Caddyfile").read_bytes()
    current = stack.state/"synapse/homeserver.yaml"
    if (broker.digest(home) != rec["homeserver"] or broker.digest(proxy) != rec["proxy"]
            or current.read_bytes() not in (home, profile.configuration(home, groups))
            or broker.PROXY.read_bytes() not in (proxy, profile.proxy(proxy, groups))):
        raise ValueError("Deployment configuration drifted since the snapshot")
    for name, entry in rec["files"].items():
        if (broker.source_hash(broker.SOURCE / name) not in entry.values()
                or broker.source_hash(saved / name) != entry["before"]):
            raise ValueError("Rollback bytes changed: " + name)
    # The original file was serving before installation. A failed reload can leave
    # the proxy stopped, so recovery must not depend on executing Caddy inside it.
    broker.write_private(broker.PROXY, proxy)
    stack.compose("up", "-d", "--no-deps", "--force-recreate", "--wait", "proxy")
    broker.stop_broker(stack)
    broker.PREVIOUS = saved
    broker.restore_original_files(rec)
    broker.write_private(current, home)
    broker.start_broker(stack)
    wait_probe(False, groups, profile)
    broker.write_private(saved / "phase", b"rolled-back\n")


def install(stack, bundle, manifest, groups, archive, profile=DEFAULT):
    saved = stack.state / profile.saved_name
    if saved.exists():
        phase = (saved / "phase").read_text().strip()
        rec = json.loads((saved / "manifest.json").read_text())
        if phase == "open" and rec["revision"] == manifest["revision"]:
            if groups != rec["groups"]:
                raise ValueError("Installed group option differs")
            verify_active(stack, saved, rec, profile)
            wait_probe(True, groups, profile)
            return
        if phase != "rolled-back" or rec["revision"] != manifest["revision"]:
            raise ValueError("Recover the existing rollout before retrying")
    files = inspect(bundle, manifest, profile)
    current = stack.state / "synapse/homeserver.yaml"
    home, proxy = current.read_bytes(), broker.PROXY.read_bytes()
    new_home, new_proxy = profile.configuration(home, groups), profile.proxy(proxy, groups)
    broker.require_archive(archive)
    with archive.open("rb") as handle:
        if handle.readline(90).rstrip() != b"age-encryption.org/v1" or not 0 <= time.time()-archive.stat().st_mtime <= 86400:
            raise ValueError("Use the fresh encrypted backup from this rollout")
    cohort_counts(current.parent, (bundle / "issuer.spki.b64").read_text())
    validate_proxy(stack, new_proxy)
    profile.health(False, groups)
    if saved.exists():
        saved.rename(saved.with_name(saved.name + "-prior-" + str(time.time_ns())))
    make_snapshot(saved, files, home, proxy, groups, manifest["revision"])
    try:
        broker.stop_broker(stack)
        for name, entry in files.items():
            if entry["before"] == entry["after"]:
                continue
            target = broker.SOURCE / name
            broker.write_private(target, (bundle / "payload" / name).read_bytes(),
                                 stat.S_IMODE(target.stat().st_mode) if target.exists() else 0o644)
        broker.write_private(current, new_home)
        broker.start_broker(stack)
        broker.write_private(saved / "phase", b"opening\n")
        broker.proxy_replace(stack, new_proxy)
        verify_active(stack, saved, json.loads((saved / "manifest.json").read_text()), profile)
        wait_probe(True, groups, profile)
    except BaseException:
        rollback(stack, saved, manifest, profile)
        raise
    broker.write_private(saved / "phase", b"open\n")


def verify_active(stack, saved, record, profile=DEFAULT):
    group = record["groups"]
    if not profile.home_matches((saved / "homeserver.before").read_bytes(),
                                (stack.state / "synapse/homeserver.yaml").read_bytes(), group):
        raise ValueError("Installed homeserver settings differ")
    if broker.PROXY.read_bytes() != profile.proxy((saved / "Caddyfile").read_bytes(), group):
        raise ValueError("Installed ingress differs")
    if any(broker.source_hash(broker.SOURCE / name) != entry["after"] for name, entry in record["files"].items()):
        raise ValueError("Installed server sources differ")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preflight", "install", "status", "rollback"))
    parser.add_argument("--group-calls", action="store_true")
    parser.add_argument("--verified-archive", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    if os.getuid() == 0 or broker.STATE.stat().st_uid != os.getuid():
        raise ValueError("Use the existing Messenger service owner")
    bundle = Path(__file__).resolve().parent
    manifest = json.loads((bundle / "manifest.json").read_text())
    profile = DEFAULT
    if manifest.get("profile") == "billing":
        from release_stripe_followup import BillingProfile
        profile = BillingProfile()
    manager = manifest["files"]["deploy/manage.py"]
    if broker.source_hash(broker.SOURCE / "deploy/manage.py") not in (*manager["before"], manager["after"]):
        raise ValueError("Installed deployment manager differs")
    operator = broker.load_manager()
    stack = operator.Stack(broker.STATE)
    if stack.meta["domain"] != broker.DOMAIN or stack.meta["mode"] != "tunnel":
        raise ValueError("Deployment identity mismatch")
    with operator.locked(stack.state):
        saved = stack.state / profile.saved_name
        pin = (bundle / "issuer.spki.b64").read_text()
        if broker.digest(pin.encode()) != manifest["issuer_sha256"]:
            raise ValueError("Android issuer pin differs")
        counts = cohort_counts(stack.state / "synapse", pin)
        if args.action in ("preflight", "install"):
            verify_issuer(stack, pin)
        if args.action == "install":
            install(stack, bundle, manifest, args.group_calls, args.verified_archive, profile)
        elif args.action == "rollback":
            rollback(stack, saved, manifest, profile)
        elif args.action == "preflight":
            inspect(bundle, manifest, profile)
            profile.configuration((stack.state / "synapse/homeserver.yaml").read_bytes(), args.group_calls)
            validate_proxy(stack, profile.proxy(broker.PROXY.read_bytes(), args.group_calls))
            stack.compose("config", "--quiet")
            stack.compose("exec", "-T", "synapse", "python", "-c", "import synapse; assert synapse.__version__=='1.165.0'")
            profile.health(False, args.group_calls)
        else:
            phase = (saved / "phase").read_text().strip() if saved.is_dir() else "original"
            if phase == "open":
                rec = json.loads((saved / "manifest.json").read_text())
                verify_active(stack, saved, rec, profile)
                profile.health(True, rec["groups"])
            elif phase in ("original", "rolled-back"):
                inspect(bundle, manifest, profile)
                profile.health(False, args.group_calls)
            else:
                raise ValueError("Interrupted deployment; use the recorded snapshot to roll back")
            print("phase:", phase)
        print("Existing complimentary cohort:", counts["remaining"], "remaining of", counts["original"])


if __name__ == "__main__":
    main()
