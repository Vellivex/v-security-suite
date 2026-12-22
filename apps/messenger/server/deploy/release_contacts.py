#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Enable exact contact lookups on the reviewed single-host Messenger pilot."""

import argparse
import base64
from contextlib import closing
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import stat
import subprocess
import sys
from tempfile import TemporaryDirectory
import time

# Run from a separately verified release tree, never import installed source.
sys.dont_write_bytecode = True
STAGE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(STAGE / "deploy"))
from manage import project_name
from release_broker import DOMAIN, SOURCE, STATE, digest, write_private
from vellivex_contact_state import ContactBook

# Match the installed files, including the earlier management utility still in
# use on this pilot. Never infer the active version from a Git branch or tag.
BEFORE = {
    "vellivex_email_auth.py": "37efbbc236d208d4b0b787f3a69c7299bfad4fd49a6b08b8da6c0f649ce83395",
    "vellivex_email_state.py": "2ddf02fa8fe5645aaa3c4749cb7fb11418a696e2e02ca6626395cd57ba9a0731",
    "deploy/manage.py": "0f766049f57c4ad7a73ab160a485553a1a9a90fcbdf7ad37c3fc96ac49910e09",
    "vellivex_contacts.py": None,
    "vellivex_contact_state.py": None,
}
AFTER = {
    "vellivex_email_auth.py": "55877f1cb5c81f7756c395b855e7af04a965f818cc6f25d62a6ee45deb803f99",
    "vellivex_email_state.py": "de0b0ac3994f988e085c6b6c663a3d4765155e6422b8d2640c790293a14069f4",
    "deploy/manage.py": "d06a6e6ec559c7cd9b9108d57fa7baf5dff4b3a2b257aa0118243a9888a7f65d",
    "vellivex_contacts.py": "6ed62a42121982cfdbc398c593469bb7abc2464a572bbd7b3dc77d4f7ab69b82",
    "vellivex_contact_state.py": "0d912cc17b85c014603c6e78b351fea265224ebe801510085638b4d546fba75c",
}
UNCHANGED = {
    "vellivex_group_calls.py": "8a47d59bb3fb211dd9fd813913e0595591ca4d41679540d05fdeb291e35432c5",
    "vellivex_group_capacity.py": "bd835d7fed85b48fc6709ebb5b304a875695c46f77028be9c92b2fb76fa08176",
    "vellivex_erasure.py": "ec6e0799403bde1cdb28ca92a16c64ead9767719cce6ef0907926c302f544ba3",
}
COMPOSE = {
    "compose.yaml": "2fcf21a9b7a9ed91447efae991fedc14f4d3d673f5346f29f42042a7157377de",
    "compose.tunnel.yaml": "f971f1e422854f511591d40ce7724cef6dac452822ac1b93d8973a362a363c99",
}
IMAGES = {
    "synapse": "ghcr.io/element-hq/synapse:v1.165.0@sha256:673b4223c81a7634fd07d832b939a58f97081cfdaae7cdd2d1664cdcf7611b62",
    "proxy": "docker.io/library/caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0",
    "database": "docker.io/library/postgres:17.12-bookworm@sha256:40865bc877a289da75963d97d72b59633f639fc5af7a4e856bfa3714cae5b536",
}
PROXY_HASH = "b731275016ebb0903c94f400cacc2ab9034f85472c340d1eb7f731ed4bdb2f50"
PREFIX = b"/_synapse/client/vellivex/contacts/"
SUFFIX = b"".join(b" " + PREFIX + x for x in (b"self", b"username", b"link", b"resolve"))
SAVED = "contact-service-v1"
MODULES = {"vellivex_email_auth.EmailCodeModule", "vellivex_group_calls.GroupCallRelay",
           "vellivex_group_capacity.MessengerGroupCapacity"}


class Refused(Exception):
    """Only fixed, non-sensitive diagnostics may reach the console."""


def require(ok, reason):
    if not ok:
        raise Refused(reason)


def owned(path, *, private=True, directory=False):
    info = path.lstat()
    valid = stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode) and info.st_nlink == 1
    require(valid and info.st_uid == os.getuid() and path.resolve() == path and
            not info.st_mode & (0o077 if private else 0o022), "Unsafe file ownership, permissions or links.")
    return info


def read(path, private=True):
    info = owned(path, private=private)
    require(info.st_size < 2**20, "Unexpected deployment file size.")
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
        require(os.path.samestat(info, os.fstat(source.fileno())), "A deployment file changed.")
        return source.read()


def file_hash(path):
    return digest(read(path, False)) if path.exists() or path.is_symlink() else None


def verified_backup(receipt, verified_sha256):
    # The operator supplies two independent observations. The private receipt
    # records the storage digest. The separate argument comes from the verifier
    # that downloaded, decrypted and checked the archive off this host.
    require(receipt is not None and re.fullmatch(r"[0-9a-f]{64}", verified_sha256 or ""),
            "An independent backup verification receipt and digest are required.")
    data = json.loads(read(receipt))
    required = {"domain", "encrypted_bytes", "created_at", "verified_at", "s3_sha256",
                "s3_encryption", "age_decrypted", "pg_restore_17", "sqlite_integrity"}
    require(type(data) is dict and set(data) == required and data["domain"] == DOMAIN
            and data["s3_encryption"] == "AES256"
            and all(data[key] is True for key in ("age_decrypted", "pg_restore_17", "sqlite_integrity"))
            and all(type(data[key]) is int for key in ("created_at", "verified_at", "encrypted_bytes"))
            and data["encrypted_bytes"] > 128, "Incomplete independent backup evidence.")
    now = time.time()
    require(now - 86400 <= data["created_at"] <= data["verified_at"] <= now,
            "Use a backup created and independently verified in the last day.")
    expected = base64.b64encode(bytes.fromhex(verified_sha256)).decode("ascii")
    require(data["s3_sha256"] == expected, "Encrypted backup digests do not match.")


def backup_upgrade(original, reviewed):
    # Keep the pilot's existing erasure implementation, restore, startup and
    # settings intact. Install only the reviewed archive writer and packer.
    # Contact-aware recovery uses a fresh complete release on an unpublished host.
    require(digest(original) == BEFORE["deploy/manage.py"], "Unexpected installed manager.")
    for start, old_end, new_end in ((b"def pack(", b"def unpack(", b"def unpack("),
                                    (b"def backup(", b"def restore(", b"def verified_closure_rows(")):
        original = (original[:original.index(start)] + reviewed[reviewed.index(start):reviewed.index(new_end)]
                    + original[original.index(old_end):])
    require(digest(original) == AFTER["deploy/manage.py"], "Backup compatibility patch differs.")
    return original


def ingress(raw):
    lines = raw.splitlines(keepends=True)
    match = [i for i, line in enumerate(lines) if line.lstrip().startswith(b"@matrix path ")]
    require(len(match) == 1, "Unexpected route matcher.")
    i = match[0]
    ending = b"\r\n" if lines[i].endswith(b"\r\n") else b"\n"
    line = lines[i].removesuffix(ending).removesuffix(SUFFIX)
    lines[i] = line + ending
    original = b"".join(lines)
    require(PREFIX not in original and digest(original) == PROXY_HASH, "Unrecognised Caddy configuration.")
    lines[i] = line + SUFFIX + ending
    updated = b"".join(lines)
    require(raw in (original, updated), "Unexpected contact route edits.")
    return original, updated


def schema(db):
    return dict(db.execute("SELECT name,sql FROM sqlite_master WHERE name GLOB 'contact_*'"))


def check_database(data):
    # No EmailState constructor here. It migrates and prunes on startup.
    path = data / "email.sqlite"
    owned(path)
    wal = data / "email.sqlite-wal"
    shm = data / "email.sqlite-shm"
    for extra in (wal, shm, data / "email.sqlite-journal"):
        if extra.exists() or extra.is_symlink():
            owned(extra)
    require(not (data / "email.sqlite-journal").exists(), "A broker recovery journal needs review.")
    mode = "mode=ro"
    if not wal.exists():
        # Do not create WAL sidecars on a cleanly closed database.
        mode += "&immutable=1"
    else:
        require(shm.is_file(), "Incomplete broker WAL state.")
    with closing(sqlite3.connect(path.as_uri() + "?" + mode, uri=True, timeout=3)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("BEGIN")
        require(db.execute("PRAGMA quick_check").fetchall() == [("ok",)], "Broker integrity check failed.")
        require(not db.execute("SELECT 1 FROM erasure_restore_queue LIMIT 1").fetchone(),
                "Finish pending closure reconciliation first.")
        columns = {r[1] for r in db.execute("PRAGMA table_info(erasure_authorizations)")}
        require({"localpart", "state", "previous_digest", "erase_uploads", "credential_hash"} <= columns,
                "The broker closure schema differs.")
        present = schema(db)
        with closing(sqlite3.connect(":memory:")) as sample:
            # Exercise the migration against the actual table definition only,
            # without copying account rows, keys, challenge data or receipts.
            sample.execute(db.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name='erasure_authorizations'").fetchone()[0])
            ContactBook.install(sample)
            require(not present or present == schema(sample), "Existing contact schema differs.")
        require(wal.exists() or "immutable" in mode, "Broker storage changed during preflight.")
        if "immutable" in mode:
            require(not wal.exists(), "Broker activity changed during preflight. Retry.")
        return bool(present)


def check_settings(state):
    owned(state, directory=True)
    data = state / "synapse"
    owned(data, directory=True)
    meta = json.loads(read(state / "deployment.json"))
    require(meta == {"format": 1, "domain": DOMAIN, "mode": "tunnel", "uid": os.getuid(),
                     "gid": os.getgid(), "project": project_name(state)}, "Wrong deployment, ingress mode or owner.")
    require(not os.path.lexists(state / "restore-in-progress"), "An interrupted restore blocks this update.")
    home = json.loads(read(data / "homeserver.yaml"))
    modules = {row["module"]: row["config"] for row in home["modules"]}
    require(len(home["modules"]) == len(MODULES) and set(modules) == MODULES and
            home.get("server_name") == DOMAIN and not home.get("worker_app") and not home.get("instance_map")
            and not home.get("enable_registration") and not home.get("allow_guest_access")
            and home.get("federation_domain_whitelist") == [] and home["database"]["name"] == "psycopg2",
            "Unexpected homeserver, worker or module settings.")
    email = modules["vellivex_email_auth.EmailCodeModule"]
    require(email["mode"] == "smtp" and email["database"] == "/data/email.sqlite"
            and email["identity_secret_file"] == "/data/identity-secret"
            and email["otp_secret_file"] == "/data/otp-secret", "Wrong broker database or identity binding.")
    for name in ("identity-secret", "otp-secret"):
        owned(data / name)
    return check_database(data)

# Only selected metadata is read. Never dump container environments, commands,
# health logs, the live Compose configuration or any database credentials.
METADATA = {
    "image": ".Config.Image", "user": ".Config.User", "status": ".State.Status",
    "mounts": ".Mounts", "ports": ".HostConfig.PortBindings",
    "project": '(index .Config.Labels "com.docker.compose.project")',
    "service": '(index .Config.Labels "com.docker.compose.service")',
    "files": '(index .Config.Labels "com.docker.compose.project.config_files")',
}
FORMAT = "\n".join("{{json " + value + "}}" for value in METADATA.values())
FORMAT += "\n{{if .State.Health}}{{json .State.Health.Status}}{{else}}null{{end}}"

# This runs *inside* Synapse. Use loopback only, no redirects, no account,
# invalidation, authentication headers, mail delivery or response-body output.
CHECK = """
import hashlib, http.client, json, os, sys
from pathlib import Path
if os.environ.get('PYTHONPATH') != '/module': sys.exit(2)
for name,expected in json.loads(sys.argv[1]).items():
    p = Path('/module') / name
    actual = hashlib.sha256(p.read_bytes()).hexdigest() if p.is_file() else None
    if expected != actual: sys.exit(3)
for op,fields in [('self', {}), ('resolve', {'username':'probe'}),
                  ('username', {'username':None,'revision':0}), ('link', {'action':'revoke','revision':0})]:
    c = http.client.HTTPConnection('127.0.0.1',8008,timeout=5)
    c.request('POST','/_synapse/client/vellivex/contacts/'+op,
              json.dumps(fields),{'Content-Type':'application/json'})
    r = c.getresponse()
    if sys.argv[2] == 'enabled':
        if r.status!=401 or json.loads(r.read(2048)).get('errcode')!='M_MISSING_TOKEN': sys.exit(4)
    elif r.status not in (400,404): sys.exit(5)
    c.close()
"""


class Runtime:
    def __init__(self, source, state):
        self.source = source
        self.state = state
        self.project = project_name(state)
        self.files = [str(source / "deploy" / name) for name in COMPOSE]
        self.compose = ["compose", "--env-file", "/dev/null", "--project-name", self.project]
        for name in self.files:
            self.compose += ["--file", name]

    def run(self, *args, data=None):
        # Do not follow DOCKER_HOST, contexts or Compose overrides to a different host.
        env = {"PATH": os.defpath, "HOME": str(Path.home()), "MESSENGER_STATE": str(self.state),
               "MESSENGER_UID": str(os.getuid()), "MESSENGER_GID": str(os.getgid())}
        result = subprocess.run(["docker", "--host", "unix:///var/run/docker.sock", *args],
                                env=env, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                timeout=180, check=True)
        return result.stdout

    def info(self, service):
        ids = self.run(*self.compose, "ps", "--all", "--quiet", service).split()
        require(len(ids) == 1 and re.fullmatch(b"[0-9a-f]{64}", ids[0]), "Expected one Compose container.")
        output = self.run("inspect", "--type", "container", "--format", FORMAT, ids[0].decode())
        fields = dict(zip([*METADATA, "health"], map(json.loads, output.splitlines()), strict=True))
        self.validate(service, fields)
        return fields

    def validate(self, service, fields):
        require(fields["project"] == self.project and fields["service"] == service
                and fields["files"] == ",".join(self.files) and fields["image"] == IMAGES[service],
                "Installed project, Compose files or pinned image differ.")
        ports = fields["ports"] or {}
        mounts = fields["mounts"]
        if service == "proxy":
            require(ports == {"80/tcp": [{"HostIp": "127.0.0.1", "HostPort": "8080"}]},
                    "Unexpected proxy port exposure.")
            expected = {"/etc/caddy/Caddyfile": ("bind", str(self.state / "Caddyfile"), False),
                        "/config": ("volume", self.project + "_caddy_config", True),
                        "/data": ("volume", self.project + "_caddy_data", True)}
        else:
            require(not ports, "Unexpected host port exposure.")
            if service == "database":
                return
            require(fields["user"] == f"{os.getuid()}:{os.getgid()}", "Synapse process owner differs.")
            expected = {"/data": ("bind", str(self.state / "synapse"), True),
                        "/module": ("bind", str(self.source), False)}
        observed = {item["Destination"]: (item["Type"], item.get("Name") if item["Type"] == "volume"
                                          else item["Source"], item["RW"]) for item in mounts}
        require(len(mounts) == len(expected) and observed == expected, "Unexpected active mount layout.")

    def verify(self, enabled, proxy, interrupted=False):
        for name in IMAGES:
            if interrupted and name == "proxy" and not self.run(*self.compose, "ps", "--all", "--quiet", name).strip():
                # A failed proxy recreation may have removed its old container.
                continue
            info = self.info(name)
            if interrupted and name != "database":
                require(info["status"] in ("running", "exited", "created", "restarting"),
                        "Unexpected container state during recovery.")
            else:
                require(info["status"] == "running" and (name == "proxy" or info["health"] == "healthy"),
                        "Compose service is not healthy.")
        if interrupted:
            return
        actual = self.run(*self.compose, "exec", "-T", "proxy", "sha256sum", "/etc/caddy/Caddyfile")
        require(actual.split()[0].decode() == digest(proxy), "Mounted Caddy configuration differs.")
        self.run(*self.compose, "exec", "-T", "synapse", "python", "-B", "-c", CHECK,
                 json.dumps(AFTER if enabled else BEFORE), "enabled" if enabled else "disabled")

    def validate_proxy(self, proxy):
        self.run(*self.compose, "exec", "-T", "proxy", "caddy", "adapt",
                 "--config", "-", "--adapter", "caddyfile", data=proxy)

    def stop(self):
        self.run(*self.compose, "stop", "--timeout", "30", "synapse")
        require(self.info("synapse")["status"] in ("created", "exited"), "Synapse did not stop.")

    def start(self):
        args = [*self.compose, "up", "-d", "--no-deps", "--no-build", "--pull", "never",
                "--wait", "--wait-timeout", "150"]
        self.run(*args, "--no-recreate", "synapse")
        # The proxy uses a single-file bind mount. A restart alone retains the
        # old inode after atomic replacement. Only this container is recreated.
        self.run(*args, "--force-recreate", "proxy")


class Rollout:
    def __init__(self, source=SOURCE, state=STATE, runtime=None):
        self.source, self.state = source, state
        self.runtime = runtime or Runtime(source, state)
        self.saved = state / SAVED
        self.proxy = state / "Caddyfile"

    def payload(self, name):
        data = read(STAGE / name, False)
        if name == "deploy/manage.py":
            original = self.saved / "manage.py" if os.path.lexists(self.saved) else self.source / name
            data = backup_upgrade(read(original, False), data)
        require(digest(data) == AFTER[name], "Staged contact release differs.")
        return data

    def inventory(self):
        require(self.source != STAGE and not self.state.is_relative_to(self.source)
                and not self.source.is_relative_to(self.state), "Use an independent staging checkout.")
        for directory in (self.source, self.source / "deploy"):
            owned(directory, directory=True, private=False)
        for name, pin in COMPOSE.items():
            require(file_hash(self.source / "deploy" / name) == pin, "Unexpected Compose definition.")
        for name, pin in UNCHANGED.items():
            require(file_hash(self.source / name) == pin, "Installed dependency differs from reviewed source.")
        for name in AFTER:
            compile(self.payload(name), name, "exec")
        observed = {name: file_hash(self.source / name) for name in BEFORE}
        require(all(value in (BEFORE[name], AFTER[name]) for name, value in observed.items()),
                "Local source edits detected. No custom code will be replaced.")
        proxy = read(self.proxy)
        original, enabled = ingress(proxy)
        if observed == BEFORE and proxy == original:
            return "original"
        if observed == AFTER and proxy == enabled:
            return "enabled"
        return "partial"

    def snapshot(self):
        # Never snapshot homeserver.yaml, credentials, databases, tokens or media.
        with TemporaryDirectory(dir=self.state) as directory:
            save = Path(directory) / "originals"
            save.mkdir(mode=0o700)
            modes = {}
            for name, pin in BEFORE.items():
                if pin:
                    path = self.source / name
                    data = read(path, False)
                    require(digest(data) == pin, "Source changed before capture.")
                    modes[name] = stat.S_IMODE(path.stat().st_mode)
                    write_private(save / path.name, data)
            original, _ = ingress(read(self.proxy))
            write_private(save / "Caddyfile", original)
            write_private(save / "modes", json.dumps(modes).encode())
            write_private(save / "phase", b"original")
            require(not os.path.lexists(self.saved), "A previous snapshot is already present.")
            save.rename(self.saved)
            self.sync(self.state)

    @staticmethod
    def sync(directory):
        descriptor = os.open(directory, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)

    def verify_snapshot(self):
        if not os.path.lexists(self.saved):
            return None
        owned(self.saved, directory=True)
        phase = read(self.saved / "phase").decode()
        require(phase in ("original", "enabled", "installing", "rolling-back"), "Unknown deployment state.")
        modes = json.loads(read(self.saved / "modes"))
        require(digest(read(self.saved / "Caddyfile")) == PROXY_HASH, "Original proxy snapshot differs.")
        for name, pin in BEFORE.items():
            if pin:
                require(digest(read(self.saved / Path(name).name)) == pin
                        and modes[name] in (0o600, 0o640, 0o644, 0o700, 0o750, 0o755),
                        "Original source snapshot differs.")
        return phase

    def replace(self, enabled):
        require(self.verify_snapshot() is not None, "Missing deployment snapshot.")
        self.inventory()
        modes = json.loads(read(self.saved / "modes"))
        for name, desired in (AFTER if enabled else BEFORE).items():
            path = self.source / name
            current = file_hash(path)
            if current == desired:
                continue
            require(current == (BEFORE if enabled else AFTER)[name], "Source changed during rollout.")
            if desired:
                payload = self.payload(name) if enabled else read(self.saved / path.name)
                require(digest(payload) == desired, "Replacement bytes differ.")
                write_private(path, payload, modes.get(name, 0o644))
            else:
                path.unlink()
                self.sync(path.parent)
        original, updated = ingress(read(self.proxy))
        write_private(self.proxy, updated if enabled else original)
        require(self.inventory() == ("enabled" if enabled else "original"), "Replacement verification failed.")

    def transition(self, enabled):
        phase = self.saved / "phase"
        write_private(phase, b"installing" if enabled else b"rolling-back")
        self.runtime.stop()
        check_settings(self.state)
        self.replace(enabled)
        self.runtime.start()
        self.runtime.verify(enabled, read(self.proxy))
        require(check_settings(self.state) or not enabled, "Contact tables were not initialised.")
        require(self.inventory() == ("enabled" if enabled else "original"), "Deployment drift detected.")
        write_private(phase, b"enabled" if enabled else b"original")

    def execute(self, action, *, restart=False, receipt=None, verified_sha256=None):
        require(action in ("dry-run", "install", "rollback"), "Select a supported action.")
        require((action == "dry-run") != restart, "Changing services requires an explicit --restart.")
        owned(self.state, directory=True)
        lock = self.state / "deployment.lock"
        owned(lock)
        # Use the same deployment lock as the manager, without creating a dry-run file.
        with os.fdopen(os.open(lock, os.O_RDONLY | os.O_NOFOLLOW), "rb") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            tables = check_settings(self.state)
            status = self.inventory()
            phase = self.verify_snapshot()
            interrupted = phase in ("installing", "rolling-back")
            require(interrupted or (phase or "original") == status, "Missing snapshot or unexpected partial update.")
            require(not (status == "enabled" and not tables) or interrupted, "Missing contact tables.")
            self.runtime.verify(status == "enabled", read(self.proxy), interrupted=interrupted)
            if not interrupted:
                before, after = ingress(read(self.proxy))
                self.runtime.validate_proxy(before if status == "enabled" else after)
            if action == "dry-run":
                if receipt is not None or verified_sha256 is not None:
                    verified_backup(receipt, verified_sha256)
                return "interrupted" if interrupted else status
            require(not interrupted or action == "rollback", "Resume the interrupted rollback before installing.")
            if not interrupted and (status == "enabled") == (action == "install"):
                return status
            verified_backup(receipt, verified_sha256)
            if action == "rollback":
                require(phase is not None, "No original snapshot is available.")
                self.transition(False)
                return "original"
            if phase is None:
                self.snapshot()
            try:
                self.transition(True)
            except BaseException:
                # Explicit install consent covers recovery of that same attempt.
                # No old database file is restored over newer user data.
                self.transition(False)
                raise Refused("Activation failed. Original service was restored.") from None
            return "enabled"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("dry-run", "install", "rollback"), default="dry-run", nargs="?")
    parser.add_argument("--receipt", type=Path)
    parser.add_argument("--verified-sha256", help="Independent encrypted archive SHA-256 in lowercase hex.")
    parser.add_argument("--restart", action="store_true", help="Authorise the service interruption and recovery.")
    options = parser.parse_args()
    os.umask(0o077)
    try:
        require(os.getuid() != 0 and os.getuid() == os.geteuid(), "Run as the existing unprivileged service owner.")
        result = Rollout().execute(options.action, restart=options.restart, receipt=options.receipt,
                                   verified_sha256=options.verified_sha256)
    except Refused as failure:
        print(failure, file=sys.stderr)
        return 1
    except (Exception, KeyboardInterrupt):
        print("Deployment check or operation failed. Review the private state and use dry-run before recovery.",
              file=sys.stderr)
        return 1
    print("Contact service state", result)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
