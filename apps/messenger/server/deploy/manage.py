# SPDX-License-Identifier: GPL-3.0-or-later
"""Manage an isolated Vellivex Messenger private beta on its owner’s Linux host."""

import argparse
from contextlib import closing, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import pwd
import re
import secrets
import shutil
import sqlite3
import stat
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory

BUNDLE = Path(__file__).resolve().parent
sys.path.insert(0, str(BUNDLE.parent))

from vellivex_email_state import EmailState, InvalidEmail, normalize_email, signup_limits

OWNER_EMAIL = "v@vellivex.com"
STABLE_FILES = ("identity-secret", "synapse-signing.key", "macaroon-secret", "invited-emails")
HOSTNAME = re.compile(r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\Z")
PILOT_DATABASES = ("hardened.sqlite", "media-budget.sqlite", "hardened-grandfather.sqlite")
FORMAT = 1
STOPPED_STATES = {"created", "dead", "exited"}
ACTIVE_STATES = {"paused", "restarting", "running"}
COMPOSE_STATES = STOPPED_STATES | ACTIVE_STATES | {"removing"}


def private_read(path: Path, *, strip=True) -> str:
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "r", encoding="utf-8", newline="") as handle:
        check_private(os.fstat(handle.fileno()), stat.S_ISREG, path)
        contents = handle.read()
        return contents.strip() if strip else contents


def check_private(info, is_kind, path):
    if not is_kind(info.st_mode) or info.st_mode & 0o077 or info.st_uid != os.geteuid():
        raise ValueError(f"Expected a private path owned by this user: {path}")


def fsync_path(path: Path, flags: int = 0) -> None:
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | flags)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def fsync_tree(path: Path) -> None:
    for entry in path.iterdir():
        mode = entry.lstat().st_mode
        if stat.S_ISDIR(mode):
            fsync_tree(entry)
        elif stat.S_ISREG(mode):
            fsync_path(entry)
        else:
            raise ValueError("Restore staging contains a nonregular entry")
    fsync_path(path, os.O_DIRECTORY)


def atomic_write(path: Path, content: str) -> None:
    temporary = path.with_name("." + path.name + "." + secrets.token_hex(8))
    try:
        fd = os.open(temporary, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
        fsync_path(path.parent, os.O_DIRECTORY)
    finally:
        temporary.unlink(missing_ok=True)


def write_config(path: Path, config: dict) -> None:
    # JSON is a subset of YAML and keeps generated secrets safely quoted.
    atomic_write(path, json.dumps(config, indent=2) + "\n")


def private_directory(path: Path) -> None:
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    check_private(path.lstat(), stat.S_ISDIR, path)


def project_name(paths: Path) -> str:
    return "vellivex-messenger-" + hashlib.sha256(os.fsencode(paths)).hexdigest()[:10]


def parse_addresses(values: list[str]) -> set[str]:
    try:
        return {normalize_email(address) for address in values}
    except InvalidEmail:
        raise ValueError("Every invited address must be a valid email address") from None


def config_for(domain: str, postgres_password: str, smtp_host: str, smtp_sender: str,
               smtp_username: str, smtp_port: int, macaroon_secret: str) -> dict:
    return {
        "server_name": domain,
        "public_baseurl": f"https://{domain}/",
        "report_stats": False,
        # Online activity and pre-join profile disclosure are unnecessary for Messenger.
        "presence": {"enabled": False},
        "user_ips_max_age": "1d",
        "require_auth_for_profile_requests": True,
        "allow_profile_lookup_over_federation": False,
        "include_profile_data_on_invite": False,
        "signing_key_path": "/data/synapse-signing.key",
        "macaroon_secret_key": macaroon_secret,
        "media_store_path": "/data/media",
        "max_upload_size": "12M",
        "rc_invites": {"per_room": {"per_second": 0.3, "burst_count": 99}},
        "log_config": "/data/logging.yaml",
        "database": {
            "name": "psycopg2",
            "args": {"database": "messenger", "user": "messenger", "password": postgres_password,
                     "host": "database", "cp_min": 2, "cp_max": 5},
        },
        "listeners": [{
            "port": 8008,
            "type": "http",
            "tls": False,
            "bind_addresses": ["0.0.0.0"],
            "x_forwarded": True,
            "resources": [{"names": ["client"], "compress": False}],
        }],
        "enable_registration": False,
        "allow_guest_access": False,
        "password_config": {"enabled": False},
        "federation_domain_whitelist": [],
        "trusted_key_servers": [],
        "allow_public_rooms_without_auth": False,
        "encryption_enabled_by_default_for_room_type": "all",
        "modules": [{
            "module": "vellivex_email_auth.EmailCodeModule",
            "config": {
                "mode": "smtp",
                "signup_mode": "invite",
                "database": "/data/email.sqlite",
                "otp_secret_file": "/data/otp-secret",
                "identity_secret_file": "/data/identity-secret",
                "invited_emails_file": "/data/invited-emails",
                "smtp_host": smtp_host,
                "smtp_port": smtp_port,
                "smtp_sender": smtp_sender,
                "smtp_username": smtp_username,
                "smtp_password_file": "/data/smtp-password",
            },
        }, {"module": "vellivex_group_capacity.MessengerGroupCapacity", "config": {}}],
    }


DELIVERY_MODES = ("sealed", "sealed-and-log")
DELIVERY_MOUNT = "/run/vellivex-delivery"


def delivery_mount() -> dict:
    # Mount only the socket directory. A bind mount of the socket itself would
    # lose the listener on a sidecar restart. No port or second network needed.
    return {"services": {"proxy": {"volumes": [{
        "type": "bind", "source": "${MESSENGER_STATE:?Run manage.py init}/delivery-run",
        "target": DELIVERY_MOUNT, "read_only": True, "bind": {"create_host_path": False},
    }]}}}


def private_upstream_headers() -> list[str]:
    """Minimise passive identifiers without changing the route, auth or body."""
    headers = (
        "Forwarded", "Referer", "Sec-CH-*", "Accept-Language", "X-Device-ID", "X-Advertising-ID",
        "Traceparent", "Tracestate", "Baggage", "Sentry-Trace", "X-Amzn-Trace-Id", "B3", "X-B3-*",
        "X-Request-ID", "X-Correlation-ID", "CF-Ray", "CDN-Loop", "Via",
    )
    return ["            header_up User-Agent Vellivex-Messenger",
            *("            header_up -" + name for name in headers)]


def delivery_routes(domain: str, mode: str, delivery: str | None) -> list[str]:
    if delivery is None:
        return []
    if delivery not in DELIVERY_MODES or mode not in ("direct", "tunnel"):
        raise ValueError("Invalid private delivery routing policy")
    prefix = "/_synapse/client/vellivex/"
    post = [prefix + "sealed/v1/" + op for op in ("provision", "send", "poll", "ack", "revoke")]
    if delivery == "sealed-and-log":
        # Keep this in step with vellivex_transparency.origin. A custom Matrix
        # server cannot claim the Vellivex public log identity.
        if domain != "messenger.vellivex.com" and not re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,70}\.test", domain):
            raise ValueError("No key directory identity for this server")
        post.extend(prefix + "transparency/v1/" + op for op in ("log", "publish", "revoke"))
    routes = []
    for name, method, paths in (("deliveryPost", "POST", post),
                                ("deliveryHealth", "GET", [prefix + "sealed/v1/health"])):
        routes.extend([f"    @{name} {{", f"        method {method}",
                       "        path " + " ".join(paths), "    }", f"    handle @{name} {{"])
        if mode == "tunnel":
            routes.extend([f"        @{name}MissingEdge not header CF-Connecting-IP *",
                           f'        respond @{name}MissingEdge "Forbidden" 403'])
        # Keep Authorization intact. The sidecar requires it on recipient and
        # publication operations and rejects it for anonymous send/log requests.
        routes.extend([f"        reverse_proxy unix/{DELIVERY_MOUNT}/sidecar.sock {{",
                       *private_upstream_headers()])
        for header in ("X-Forwarded-For", "X-Real-IP", "CF-Connecting-IP", "True-Client-IP", "CF-IPCountry"):
            routes.append("            header_up -" + header)
        routes.extend(["        }", "    }"])
    return routes


def proxy_config(domain: str, mode: str, *, delivery: str | None = None) -> str:
    if mode == "tunnel":
        address = "http://" + domain
        guard = ["        @unknownEdge not header CF-Connecting-IP *",
                 '        respond @unknownEdge "Forbidden" 403']
        client_ip = "{http.request.header.CF-Connecting-IP}"
    else:
        address = domain
        guard = []
        client_ip = "{http.request.remote.host}"
    return "\n".join([
        "{", "    admin off", "    email " + OWNER_EMAIL, "}", "",
        address + " {",
        '    header Strict-Transport-Security "max-age=31536000"',
        *delivery_routes(domain, mode, delivery),
        "    @matrix path /_matrix/client/* /_matrix/media/* /_synapse/client/vellivex/email/request /_synapse/client/vellivex/email/verify "
        "/_synapse/client/vellivex/devices/request /_synapse/client/vellivex/devices/confirm "
        "/_synapse/client/vellivex/contacts/self /_synapse/client/vellivex/contacts/username "
        "/_synapse/client/vellivex/contacts/link /_synapse/client/vellivex/contacts/resolve "
        "/_synapse/client/vellivex/erasure/request /_synapse/client/vellivex/erasure/confirm /_synapse/client/vellivex/erasure/status /_synapse/client/vellivex/erasure/execute "
        "/_synapse/client/vellivex/hardened/status /_synapse/client/vellivex/hardened/checkout /_synapse/client/vellivex/hardened/portal "
        "/_synapse/client/vellivex/call/create /_synapse/client/vellivex/call/send /_synapse/client/vellivex/call/poll /_synapse/client/vellivex/call/end /_synapse/client/vellivex/hardened/web-access /_synapse/client/vellivex/hardened/stripe-events /_synapse/client/vellivex/media/view-once",
        "    handle @matrix {",
        *guard,
        "        reverse_proxy synapse:8008 {",
        "            header_up X-Forwarded-For " + client_ip,
        "            header_up X-Forwarded-Proto https",
        *private_upstream_headers(),
        "        }", "    }",
        '    respond "Not found" 404', "}", "",
    ])


def logging_config() -> dict:
    return {
        "version": 1,
        "disable_existing_loggers": False,
        "formatters": {"standard": {"format": "%(levelname)s %(name)s %(message)s"}},
        "handlers": {"console": {"class": "logging.StreamHandler", "formatter": "standard"}},
        "loggers": {"synapse.access.http": {"level": "WARNING"}},
        "root": {"level": "WARNING", "handlers": ["console"]},
    }


def initialize(state: Path, options) -> None:
    if os.getuid() == 0:
        raise ValueError("Use an unprivileged deployment owner with Docker access")
    domain = options.domain.lower()
    if not HOSTNAME.fullmatch(domain):
        raise ValueError("Provide a dedicated fully qualified domain")
    delivery = getattr(options, "delivery_socket", None)
    proxy = proxy_config(domain, options.mode, delivery=delivery)
    if not HOSTNAME.fullmatch(options.smtp_host.lower()) or not 1 <= options.smtp_port <= 65535:
        raise ValueError("Provide a valid SMTPS hostname and port")
    smtp_password = private_read(options.smtp_password_file)
    if not smtp_password or "\n" in smtp_password or "\r" in smtp_password or not options.smtp_username:
        raise ValueError("Provide authenticated SMTP credentials in a private password file")
    smtp_sender = next(iter(parse_addresses([options.smtp_sender])))
    private_directory(state)
    if any(state.iterdir()):
        raise ValueError("Initialization requires an empty state directory")
    data = state / "synapse"
    private_directory(data)
    private_directory(data / "media")
    postgres_password = secrets.token_hex(32)
    macaroon_secret = secrets.token_hex(32)
    for filename, contents in {
        "otp-secret": secrets.token_hex(32),
        "identity-secret": secrets.token_hex(32),
        "macaroon-secret": macaroon_secret,
        "smtp-password": smtp_password,
        "invited-emails": OWNER_EMAIL,
    }.items():
        atomic_write(data / filename, contents + "\n")
    atomic_write(state / "postgres-password", secrets.token_hex(32) + "\n")
    atomic_write(state / "postgres-app-password", postgres_password + "\n")
    write_config(data / "homeserver.yaml", config_for(
        domain, postgres_password, options.smtp_host, smtp_sender, options.smtp_username,
        options.smtp_port, macaroon_secret,
    ))
    write_config(data / "logging.yaml", logging_config())
    atomic_write(state / "Caddyfile", proxy)
    metadata = {"format": FORMAT, "domain": domain, "mode": options.mode,
                "uid": os.getuid(), "gid": os.getgid(), "project": project_name(state)}
    if delivery is not None:
        metadata["delivery_socket"] = delivery
        private_directory(state / "delivery-run")
        write_config(state / "delivery-routes.yaml", delivery_mount())
    write_config(state / "deployment.json", metadata)
    print(f"Initialized private beta configuration for {domain} in {state}")


class Stack:
    def __init__(self, state: Path):
        private_directory(state)
        self.state = state
        self.meta = json.loads(private_read(state / "deployment.json"))
        if (self.meta.get("format") != FORMAT or self.meta.get("project") != project_name(state)
                or self.meta.get("mode") not in ("direct", "tunnel")
                or self.meta.get("uid") != os.getuid() or self.meta.get("gid") != os.getgid()):
            raise ValueError("Deployment state does not match this path and owner")
        if not HOSTNAME.fullmatch(self.meta["domain"]):
            raise ValueError("The deployment's home server name is invalid")
        self.cmd = [
            "docker", "compose",
            "--project-name", self.meta["project"],
            "--file", str(BUNDLE / "compose.yaml"),
            "--file", str(BUNDLE / f"compose.{self.meta['mode']}.yaml"),
        ]
        if "delivery_socket" in self.meta:
            if self.meta["delivery_socket"] not in DELIVERY_MODES:
                raise ValueError("Invalid sidecar mode")
            run = state / "delivery-run"
            check_private(run.lstat(), stat.S_ISDIR, run)
            if run.resolve() != run:
                raise ValueError("Unsafe sidecar directory")
            for item in run.iterdir():
                info = item.lstat()
                if (item.name != "sidecar.sock" or not stat.S_ISSOCK(info.st_mode) or
                        stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.getuid() or info.st_nlink != 1):
                    raise ValueError("Only the owner-private sidecar socket may be mounted")
            override = state / "delivery-routes.yaml"
            if private_read(override, strip=False) != json.dumps(delivery_mount(), indent=2) + "\n":
                raise ValueError("Unexpected sidecar mount configuration")
            self.cmd.extend(["--file", str(override)])
        self.env = dict(os.environ, MESSENGER_STATE=str(state),
                        MESSENGER_UID=str(self.meta["uid"]), MESSENGER_GID=str(self.meta["gid"]))

    def compose(self, *args, **kwargs):
        return subprocess.run([*self.cmd, *args], env=self.env, check=True, **kwargs)

    def database(self) -> None:
        self.compose("up", "-d", "--wait", "database")
        password = private_read(self.state / "postgres-app-password")
        if not re.fullmatch(r"[0-9a-f]{64}", password):
            raise ValueError("Invalid generated application database secret")
        # The platform default local Unix socket is restricted to the database container.
        settings = (
            "SELECT 'CREATE ROLE messenger LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE' "
            "WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'messenger') \\gexec\n"
            f"ALTER ROLE messenger PASSWORD '{password}';\n"
            "ALTER DATABASE messenger OWNER TO messenger;\n"
        )
        self.compose("exec", "-T", "database", "psql", "-U", "postgres", "-d", "messenger",
                     "-v", "ON_ERROR_STOP=1", input=settings.encode(), stdout=subprocess.DEVNULL,
                     stderr=subprocess.PIPE)

    def start(self) -> None:
        if (self.state / "restore-in-progress").exists():
            raise ValueError("Complete or recover the interrupted restore before starting")
        self.database()
        data = self.state / "synapse"
        if (data / "email.sqlite").exists() and email_state(data).restored_closures():
            if any(self.service_states(service) - STOPPED_STATES for service in ("synapse", "proxy")):
                raise ValueError("Stop the restored stack before reconciling account closures")
            self.compose("run", "--rm", "--no-deps", "--entrypoint", "python", "synapse",
                         "-m", "vellivex_restore", "--config-path", "/data/homeserver.yaml")
            if email_state(data).restored_closures():
                raise ValueError("Restored account closures are still pending")
        self.compose("up", "-d", "--wait")

    def stop(self) -> None:
        self.compose("stop", "-t", "30")

    def running(self, service: str) -> bool:
        return "running" in self.service_states(service)

    def service_states(self, service: str) -> set[str]:
        result = self.compose("ps", "--all", "--format", "{{.State}}", service,
                              stdout=subprocess.PIPE, text=True)
        states = set(result.stdout.split())
        if states - COMPOSE_STATES:
            raise ValueError(f"Could not determine the Docker Compose state for {service}")
        return states

    def invite(self, addresses: list[str]) -> None:
        path = self.state / "synapse" / "invited-emails"
        old = parse_addresses(private_read(path).splitlines())
        updated = old | parse_addresses(addresses)
        if updated != old:
            atomic_write(path, "\n".join(sorted(updated)) + "\n")
            if self.running("synapse"):
                self.reload_synapse()
        print(f"Private beta invite list contains {len(updated)} address(es)")

    def reload_synapse(self) -> None:
        self.compose("restart", "synapse")
        self.compose("up", "-d", "--wait")

    def signup(self, mode: str, *, day_limit=None, month_limit=None, ip_hour_limit=None, email_hour_limit=None) -> None:
        path = self.state / "synapse" / "homeserver.yaml"
        original = private_read(path, strip=False)
        config = json.loads(original)
        matching = [module.get("config") for module in config.get("modules", [])
                    if isinstance(module, dict) and module.get("module") == "vellivex_email_auth.EmailCodeModule"]
        if len(matching) != 1 or not isinstance(matching[0], dict) or matching[0].get("mode") != "smtp":
            raise ValueError("Expected one configured Messenger SMTP email module")
        email_module = matching[0]
        overrides = dict(day_limit=day_limit, month_limit=month_limit,
                         ip_hour_limit=ip_hour_limit, email_hour_limit=email_hour_limit)
        requested = {name: value for name, value in overrides.items() if value is not None}
        if mode == "invite" or email_module.get("signup_mode") == "public":
            requested = {**{name: email_module[name] for name in overrides if name in email_module}, **requested}
        _, limits = signup_limits({"signup_mode": mode, **requested})
        if mode == "invite":
            invite_file = self.state / "synapse" / "invited-emails"
            if not parse_addresses([line for line in private_read(invite_file).splitlines() if line.strip()]):
                raise ValueError("Invite mode requires at least one invited address")
        replacement = {"signup_mode": mode, **{name: limit for name, limit in limits.items() if limit is not None}}
        if all(email_module.get(name) == value for name, value in replacement.items()):
            return
        states = self.service_states("synapse")
        if states & {"paused", "removing"}:
            raise ValueError("Unpause Synapse or let Docker finish removing it before changing signup")
        email_module.update(replacement)
        write_config(path, config)
        if states & ACTIVE_STATES:
            try:
                self.reload_synapse()
            except (OSError, subprocess.CalledProcessError, KeyboardInterrupt):
                atomic_write(path, original)
                try:
                    self.reload_synapse()
                except (OSError, subprocess.CalledProcessError):
                    print("Previous signup configuration restored, but Synapse did not become healthy.", file=sys.stderr)
                raise
        print(f"Messenger signup mode: {mode}. Code attempts: {limits['day_limit']} per rolling 24 hours."
              + (f" {limits['month_limit']} per rolling 31 days." if limits["month_limit"] is not None else ""))

    def unit(self) -> str:
        def argument(value):
            return json.dumps(str(value).replace("%", "%%").replace("$", "$$"))

        command = f"/usr/bin/python3 {argument(BUNDLE / 'manage.py')} --state-dir {argument(self.state)}"
        owner = pwd.getpwuid(self.meta["uid"]).pw_name
        return "\n".join([
            "[Unit]", "Description=Vellivex Messenger private beta", "Wants=network-online.target",
            "After=network-online.target docker.service", "Requires=docker.service", "",
            "[Service]", "Type=oneshot", "RemainAfterExit=yes", f"User={owner}", "UMask=0077",
            "TimeoutStartSec=240", f"ExecStart={command} start", f"ExecStop={command} stop", "",
            "[Install]", "WantedBy=multi-user.target", "",
        ])


@contextmanager
def locked(state: Path):
    fd = os.open(state / "deployment.lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "r+") as handle:
        fcntl.flock(handle, fcntl.LOCK_EX)
        yield


def email_state(directory: Path) -> EmailState:
    return EmailState(directory / "email.sqlite", bytes.fromhex(private_read(directory / "otp-secret")),
                      bytes.fromhex(private_read(directory / "identity-secret")))


def pack(source: Path, path: Path) -> None:
    with tarfile.open(path, "w") as archive:
        archive.add(source / "metadata.json", arcname="metadata.json")
        archive.add(source / "messenger.dump", arcname="messenger.dump")
        for name in ("erasure-closures.json", "contact-names.json", "profile-history.json"):
            if (source / name).is_file():
                archive.add(source / name, arcname=name)
        for name in PILOT_DATABASES:
            if (source / name).is_file():
                archive.add(source / name, arcname=name)
        for name in STABLE_FILES + ("media",):
            archive.add(source / "synapse" / name, arcname="synapse/" + name)


def unpack(path: Path, target: Path, *, selected: set[str] | None = None) -> None:
    with tarfile.open(path) as archive:
        files = set()
        for member in archive:
            p = PurePosixPath(member.name)
            allowed = member.isfile() and member.name in {"metadata.json", "messenger.dump", "erasure-closures.json", "contact-names.json", "profile-history.json", *PILOT_DATABASES}
            if p.parts[0:2] == ("synapse", "media"):
                allowed = True
            if len(p.parts) == 2 and p.parts[0] == "synapse" and p.parts[1] in STABLE_FILES:
                allowed = member.isfile()
            if (not allowed or p.is_absolute() or ".." in p.parts
                    or not (member.isfile() or member.isdir()) or p in files):
                raise ValueError("The backup contains an invalid path, duplicate or entry type")
            files.add(p)
        required = {PurePosixPath("metadata.json"), PurePosixPath("messenger.dump"),
                    *(PurePosixPath("synapse") / name for name in STABLE_FILES + ("media",))}
        if not required.issubset(files):
            raise ValueError("The backup is missing required entries")
        members = [m for m in archive.getmembers() if m.name in selected] if selected is not None else None
        archive.extractall(target, members=members, filter="data")


def encrypted_digest(path: Path) -> str:
    checksum = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            checksum.update(block)
    return checksum.hexdigest()


def checked_profile_archive(payload, current, archive_digest, checkpoint):
    def present(directory):
        metadata = json.loads((directory / "metadata.json").read_text())
        flag = metadata.get("profile_history")
        exists = (directory / "profile-history.json").is_file()
        if (exists and (type(flag) is not int or flag != 1)) or (not exists and flag is not None):
            raise ValueError("Profile history metadata disagrees with the backup")
        return exists

    previous, latest = present(payload), present(current)
    if not previous and not latest and checkpoint is None:
        return None
    if not previous or not latest or payload != current:
        raise ValueError("Use one current complete archive for all profile-aware restoration")
    profile = json.loads((payload / "profile-history.json").read_text())
    if (not isinstance(checkpoint, str) or not re.fullmatch(r"[a-f0-9]{64}:[a-f0-9]{64}", checkpoint)
            or not isinstance(profile, dict) or checkpoint.split(":") != [archive_digest, profile.get("head")]):
        raise ValueError("The latest independently retained profile checkpoint is required")
    return profile


def verify_profile_accounts(stack, profile, closures):
    """Check registration identity and native retirement before accepting a coupled snapshot."""
    if not profile["entries"]:
        return
    from vellivex_profile_state import Record
    domain = ":" + stack.meta["domain"]
    output = stack.compose("exec", "-T", "database", "psql", "-U", "postgres", "-d", "messenger",
                           "-XAtq", "-v", "ON_ERROR_STOP=1", "-F", "|", "-c",
                           "SELECT name,creation_ts,deactivated FROM users WHERE admin=0 AND is_guest=0 "
                           "AND appservice_id IS NULL AND user_type IS NULL", stdout=subprocess.PIPE)
    native = {}
    for line in output.stdout.decode().splitlines():
        name, ts, flag = line.split("|")
        if name.startswith("@") and name.endswith(domain):
            native[name[1:-len(domain)]] = (int(ts), int(flag))
    closed = {r[0]: r[2] for r in closures}
    records = [Record(*r) for r in profile["entries"]]
    retired = {r.old for r in records}
    for row in records:
        old = native.get(row.old)
        new = native.get(row.target)
        if (not old or old[0] != row.old_ts or old[1] not in (0, 1) or
                (row.stage == "complete" and not old[1]) or
                (row.stage == "pending" and (old[1] or new is not None)) or
                (row.stage != "pending" and (not new or new[0] != row.target_ts)) or
                (new and row.target not in retired and row.target not in closed and new[1]) or
                (new and closed.get(row.target) == "complete" and not new[1])):
            raise ValueError("Profile history and restored Matrix accounts disagree")


def prepare_profile_identity(stack):
    if any(stack.service_states(service) - STOPPED_STATES for service in ("synapse", "proxy")):
        raise ValueError("Stop the private service before provisioning a profile ledger")
    from vellivex_profile_state import ProfileLedger
    data = stack.state / "synapse"
    if not (data / "email.sqlite").is_file() or (data / "hardened-restore-review").exists():
        raise ValueError("Provision only a current, reconciled email broker")
    broker = email_state(data)
    if broker.pending_erasures() or broker.restored_closures():
        raise ValueError("Finish pending account closures before provisioning")
    ProfileLedger(broker, (), prepare=True)
    print("Profile ledger prepared. Configure an empty profile_replacement_v1 allowlist before startup.")


def backup(stack: Stack, output: Path, recipient: str) -> None:
    if output.exists() or output.is_symlink():
        raise ValueError("Choose a new backup output path")
    if not recipient.startswith("age1"):
        raise ValueError("Provide an age public recipient")
    if not stack.running("database"):
        raise ValueError("Start the database before making a backup")
    states = stack.service_states("synapse")
    if states & {"paused", "removing"}:
        raise ValueError("Unpause Synapse or let Docker finish removing it before creating a backup")
    resume = bool(states & ACTIVE_STATES)
    try:
        if states:
            stack.compose("stop", "-t", "30", "synapse")
        if stack.service_states("synapse") - STOPPED_STATES:
            raise ValueError("Could not confirm that Synapse stopped before the backup")
        with TemporaryDirectory(dir=stack.state) as work:
            temporary = Path(work)
            source_data = stack.state / "synapse"
            databases = [name for name in PILOT_DATABASES if (source_data / name).is_file()]
            for name in databases:
                with closing(sqlite3.connect((source_data / name).as_uri() + "?mode=ro", uri=True)) as src, \
                        closing(sqlite3.connect(temporary / name)) as dst:
                    src.backup(dst)
                    if dst.execute("PRAGMA quick_check").fetchone() != ("ok",):
                        raise ValueError("Could not verify private database snapshot")
                (temporary / name).chmod(0o600)
            metadata = {"format": FORMAT, "domain": stack.meta["domain"],
                        "erasure_closures": 1, "contact_names": 1, "pilot_databases": databases}
            broker = email_state(source_data) if (source_data / "email.sqlite").exists() else None
            profile = None
            if (source_data / "profile-identity-v1").exists() or (broker and broker.has_profile_ledger()):
                from vellivex_profile_state import ProfileLedger
                if broker is None:
                    raise ValueError("Missing profile broker")
                broker.profiles = ProfileLedger(broker, ())
                profile = broker.profiles.checkpoint()
                metadata["profile_history"] = 1
                atomic_write(temporary / "profile-history.json", json.dumps(profile))
            write_config(temporary / "metadata.json", metadata)
            closures = broker.export_closures() if broker else []
            if profile is not None:
                verify_profile_accounts(stack, profile, closures)
            names = broker.contacts.export_names() if broker else {"profiles": [], "claims": []}
            atomic_write(temporary / "erasure-closures.json", json.dumps(closures))
            atomic_write(temporary / "contact-names.json", json.dumps(names))
            (temporary / "synapse").symlink_to(stack.state / "synapse", target_is_directory=True)
            with (temporary / "messenger.dump").open("wb") as destination:
                stack.compose("exec", "-T", "database", "pg_dump", "-U", "postgres", "-d", "messenger",
                              "--format=custom", "--no-owner", stdout=destination)
            pack(temporary, temporary / "archive.tar")
            with TemporaryDirectory(dir=output.parent) as outgoing:
                encrypted = Path(outgoing) / "encrypted.age"
                subprocess.run(["age", "-r", recipient, "-o", str(encrypted), str(temporary / "archive.tar")],
                               check=True)
                encrypted.chmod(0o600)
                fsync_path(encrypted)
                os.link(encrypted, output, follow_symlinks=False)
                fsync_path(output.parent, os.O_DIRECTORY)
    finally:
        if resume:
            stack.compose("up", "-d", "--wait", "synapse")
    print(f"Encrypted Messenger backup saved to {output}")
    if profile is not None:
        print("Retain this checkpoint independently with the latest trusted export")
        print(encrypted_digest(output) + ":" + profile["head"])


def verified_closure_rows(payload: Path, domain: str, previous: list, identity_key: bytes) -> list:
    meta = json.loads((payload / "metadata.json").read_text())
    if (meta.get("format") != FORMAT or meta.get("domain") != domain or meta.get("erasure_closures") != 1
            or (payload / "synapse" / "identity-secret").read_bytes() != identity_key):
        raise ValueError("Closure backup does not belong to this Messenger deployment")
    rows = json.loads((payload / "erasure-closures.json").read_text())
    for records in (previous, rows):
        if not isinstance(records, list):
            raise ValueError("Invalid current closure ledger")
        for row in records:
            if not isinstance(row, list) or not 3 <= len(row) <= 5 or not all(isinstance(value, str) for value in row):
                raise ValueError("Invalid current closure record")
    by_owner = {row[0]: row for row in rows}
    for old in previous:
        newer = by_owner.get(old[0])
        if (newer is None or newer[:2] != old[:2] or newer[3:] != old[3:]
                or (old[2] == "complete" and newer[2] != "complete")):
            raise ValueError("Current closure ledger omits or conflicts with a known receipt")
    return rows


def contact_snapshot(payload: Path) -> dict:
    meta = json.loads((payload / "metadata.json").read_text())
    path = payload / "contact-names.json"
    if "contact_names" not in meta and not path.exists():
        return {"profiles": [], "claims": []}  # A pre-username backup.
    if type(meta.get("contact_names")) is not int or meta["contact_names"] != 1 or not path.is_file():
        raise ValueError("Missing or unexpected contact snapshot")
    return json.loads(path.read_text())


def restore(stack: Stack, source: Path, identity: Path, closures_from: Path | None = None,
            profile_checkpoint: str | None = None) -> None:
    if any(stack.service_states(service) - STOPPED_STATES for service in ("synapse", "proxy")):
        raise ValueError("Restore only into a freshly initialized and unpublished deployment")
    if closures_from is None:
        raise ValueError("Supply the current trusted closure backup with --closures-from before restoring")
    marker = stack.state / "restore-in-progress"
    if marker.exists():
        raise ValueError("Recover the interrupted restore before repeating it")
    prior_data = stack.state / "synapse"
    previous_data = stack.state / "synapse-before-restore"
    if previous_data.exists() or previous_data.is_symlink():
        raise ValueError("Recover the previous Synapse directory before repeating restore")
    if (prior_data / "profile-identity-v1").exists():
        raise ValueError("Restore only onto a fresh, unpublished broker")
    if any((prior_data / f"email.sqlite{suffix}").exists() for suffix in ("", "-wal", "-shm", "-journal")):
        raise ValueError("The target must never have issued a verification code")
    with TemporaryDirectory(dir=stack.state) as work:
        temporary = Path(work)
        archive_digest = encrypted_digest(source) if profile_checkpoint else None
        subprocess.run(["age", "-d", "-i", str(identity), "-o", str(temporary / "archive.tar"), str(source)],
                       check=True)
        unpack(temporary / "archive.tar", temporary / "archive")
        payload = temporary / "archive"
        source_meta = json.loads((payload / "metadata.json").read_text(encoding="utf-8"))
        has_closures = source_meta.pop("erasure_closures", None)
        previous_names = contact_snapshot(payload)
        source_meta.pop("contact_names", None)
        source_meta.pop("profile_history", None)
        databases = source_meta.pop("pilot_databases", [])
        if databases != [name for name in PILOT_DATABASES if (payload / name).is_file()]:
            raise ValueError("Missing or unexpected private database snapshot")
        ledger = payload / "erasure-closures.json"
        if (has_closures not in (None, 1) or (has_closures == 1) != ledger.is_file()
                or source_meta != {"format": FORMAT, "domain": stack.meta["domain"]}):
            raise ValueError("Backup format or Matrix server name does not match this deployment")
        restored_data = temporary / "replacement"
        shutil.copytree(prior_data, restored_data)
        for name in databases:
            with closing(sqlite3.connect((payload / name).as_uri() + "?mode=ro", uri=True)) as src:
                if src.execute("PRAGMA quick_check").fetchone() != ("ok",):
                    raise ValueError("Damaged private database snapshot")
            shutil.copyfile(payload / name, restored_data / name)
            (restored_data / name).chmod(0o600)
        atomic_write(restored_data / "hardened-restore-review",
                     "Reconcile subscriptions created after this snapshot with the billing provider before reopening checkout.\n")
        for name in STABLE_FILES:
            atomic_write(restored_data / name, (payload / "synapse" / name).read_text(encoding="utf-8"))
        rows = json.loads(ledger.read_text(encoding="utf-8")) if has_closures else []
        current = payload
        if not closures_from.samefile(source):
            current_archive = temporary / "closure-backup.tar"
            subprocess.run(["age", "-d", "-i", str(identity), "-o", str(current_archive), str(closures_from)], check=True)
            current = temporary / "closure-backup"
            unpack(current_archive, current, selected={"metadata.json", "erasure-closures.json", "contact-names.json", "profile-history.json", "synapse/identity-secret"})
        rows = verified_closure_rows(current, stack.meta["domain"], rows,
                                     (payload / "synapse" / "identity-secret").read_bytes())
        # The supplemental archive is checked for server identity above. Never reactivate
        # usernames from an earlier dump or restore an old private-link capability.
        profile = checked_profile_archive(payload, current, archive_digest, profile_checkpoint)
        current_names = contact_snapshot(current)
        if profile is not None or rows or current_names != {"profiles": [], "claims": []} or previous_names != current_names:
            broker = email_state(restored_data)
            broker.import_closures(rows)
            if profile is not None:
                from vellivex_profile_state import ProfileLedger
                broker.profiles = ProfileLedger(broker, (), prepare=True)
                broker.profiles.restore(profile, profile_checkpoint.split(":")[1])
            broker.contacts.restore_names(current_names, previous_names)
        shutil.rmtree(restored_data / "media")
        shutil.copytree(payload / "synapse" / "media", restored_data / "media")
        homeserver = json.loads(private_read(restored_data / "homeserver.yaml"))
        homeserver["macaroon_secret_key"] = private_read(restored_data / "macaroon-secret")
        if profile is not None:
            modules = [m for m in homeserver["modules"] if m["module"] == "vellivex_email_auth.EmailCodeModule"]
            if len(modules) != 1:
                raise ValueError("Missing profile-aware email module")
            modules[0]["config"]["profile_replacement_v1"] = []
        write_config(restored_data / "homeserver.yaml", homeserver)
        fsync_tree(restored_data)
        fsync_path(temporary, os.O_DIRECTORY)
        stack.database()
        tables = stack.compose(
            "exec", "-T", "database", "psql", "-U", "postgres", "-d", "messenger", "-Atc",
            "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'",
            stdout=subprocess.PIPE,
        ).stdout.strip()
        if tables != b"0":
            raise ValueError("The target PostgreSQL database must be empty")
        atomic_write(marker, "Verify PostgreSQL and Synapse data before starting.\n"
                     "The prior directory may be at synapse-before-restore.\n")
        try:
            with (payload / "messenger.dump").open("rb") as dump:
                stack.compose("exec", "-T", "database", "pg_restore", "-U", "postgres", "-d", "messenger",
                              "--role=messenger", "--no-owner", "--no-privileges", "--single-transaction",
                              "--exit-on-error", stdin=dump)
            if profile is not None:
                verify_profile_accounts(stack, profile, rows)
            os.rename(prior_data, previous_data)
            fsync_path(stack.state, os.O_DIRECTORY)
            try:
                os.rename(restored_data, prior_data)
            except OSError:
                os.rename(previous_data, prior_data)
                fsync_path(stack.state, os.O_DIRECTORY)
                raise
            fsync_path(temporary, os.O_DIRECTORY)
            fsync_path(stack.state, os.O_DIRECTORY)
        except BaseException:
            print("Restore interrupted. The public service remains stopped.", file=sys.stderr)
            raise
        marker.unlink()
        fsync_path(stack.state, os.O_DIRECTORY)
        shutil.rmtree(previous_data)
        fsync_path(stack.state, os.O_DIRECTORY)
    print("Restored PostgreSQL, server identity and media. Verify this private stack before publishing.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", required=True, type=Path)
    commands = parser.add_subparsers(dest="action", required=True)
    initial = commands.add_parser("init")
    initial.add_argument("--domain", default="messenger.vellivex.com")
    initial.add_argument("--mode", choices=["tunnel", "direct"], default="tunnel")
    initial.add_argument("--delivery-socket", choices=DELIVERY_MODES,
                         help="Route explicitly selected API paths to a separately managed local Unix socket")
    initial.add_argument("--smtp-host", required=True)
    initial.add_argument("--smtp-port", default=465, type=int)
    initial.add_argument("--smtp-username", required=True)
    initial.add_argument("--smtp-sender", default=OWNER_EMAIL)
    initial.add_argument("--smtp-password-file", required=True, type=Path)
    for name in ("check", "start", "stop", "systemd-unit"):
        commands.add_parser(name)
    additions = commands.add_parser("invite")
    additions.add_argument("email", nargs="+")
    signup = commands.add_parser("signup", help="Configure email signup for an existing deployment")
    signup.add_argument("--mode", required=True, choices=["invite", "public"])
    signup.add_argument("--day-limit", type=int)
    signup.add_argument("--month-limit", type=int)
    signup.add_argument("--ip-hour-limit", type=int)
    signup.add_argument("--email-hour-limit", type=int)
    commands.add_parser("prepare-profile-identity")
    save = commands.add_parser("backup")
    save.add_argument("output", type=Path)
    save.add_argument("--recipient", required=True)
    load = commands.add_parser("restore")
    load.add_argument("source", type=Path)
    load.add_argument("--identity", required=True, type=Path)
    load.add_argument("--closures-from", type=Path, required=True, help="Trusted encrypted backup containing current closure receipts and contact names")
    load.add_argument("--profile-checkpoint", help="Latest independently retained encrypted archive digest and profile head")
    options = parser.parse_args()
    os.umask(0o077)
    state = options.state_dir.absolute()
    try:
        if options.action == "init":
            initialize(state, options)
            return 0
        stack = Stack(state)
        with locked(state):
            match options.action:
                case "check":
                    stack.compose("config", "--quiet")
                    print("Docker Compose configuration is valid.")
                case "start":
                    stack.start()
                case "stop":
                    stack.stop()
                case "systemd-unit":
                    print(stack.unit(), end="")
                case "invite":
                    stack.invite(options.email)
                case "signup":
                    stack.signup(options.mode, day_limit=options.day_limit, month_limit=options.month_limit,
                                 ip_hour_limit=options.ip_hour_limit, email_hour_limit=options.email_hour_limit)
                case "prepare-profile-identity":
                    prepare_profile_identity(stack)
                case "backup":
                    backup(stack, options.output.absolute(), options.recipient)
                case "restore":
                    restore(stack, options.source.absolute(), options.identity.absolute(), options.closures_from, options.profile_checkpoint)
    except (ValueError, OSError, tarfile.TarError, subprocess.CalledProcessError) as error:
        if isinstance(error, subprocess.CalledProcessError):
            print(f"Required deployment command failed with exit status {error.returncode}.", file=sys.stderr)
        else:
            print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
