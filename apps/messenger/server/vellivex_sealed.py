# SPDX-License-Identifier: GPL-3.0-or-later
"""Private recipient mailboxes for the Vellivex single-host pilot.

Run behind the existing HTTPS proxy. Never expose this loopback listener directly.
The sender supplies no account identifier or bearer. Network addresses, time, size
and the opaque destination can still be observed by the transport.
"""
import argparse
import base64
from contextlib import closing, contextmanager
import hashlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import socket
import signal
import socketserver
import sqlite3
import stat
import sys
import threading
import time

SEALED = "/_synapse/client/vellivex/sealed/v1/"
TRANSPARENCY = "/_synapse/client/vellivex/transparency/v1/"
WHOAMI = "/_matrix/client/v3/account/whoami"
KEYS = "/_matrix/client/v3/keys/query"
FIELDS = {
    "provision": {"mailbox", "read", "access"},
    "send": {"mailbox", "access", "id", "data"},
    "poll": {"mailbox", "read"},
    "ack": {"mailbox", "read", "ids"},
    "revoke": {"mailbox", "read"},
}
TOKEN = re.compile(r"Bearer ([A-Za-z0-9._~+/\-=]{8,4096})")
LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
DAY = 86_400
LIFETIME = 7 * DAY
INACTIVE = 90 * DAY
ENVELOPE_BYTES = 65536
MAX_REQUEST_BYTES = 90 * 1024
MAX_RESPONSE_BYTES = 128 * 1024
OWNER_BOXES, TOTAL_BOXES = 256, 4096
BOX_ITEMS, OWNER_ITEMS, TOTAL_ITEMS = 128, 512, 4096
OWNER_BYTES, TOTAL_BYTES = 8 * 1024**2, 24 * 1024**2
OWNER_RECORDS, TOTAL_RECORDS = 8192, 65536
DATABASE_NAME = "sealed-v1.sqlite"
SECRET_NAME = "sealed-v1.secret"
# Fixed error messages. Never include request paths, tokens, account IDs or upstream errors.
ERRORS = {
    400: ("M_INVALID_PARAM", "Invalid request."),
    401: ("M_UNAUTHORIZED", "Authentication required."),
    403: ("M_FORBIDDEN", "Access denied."),
    404: ("M_NOT_FOUND", "Unavailable."),
    405: ("M_UNRECOGNIZED", "Method not allowed."),
    409: ("M_CONFLICT", "Conflict."),
    413: ("M_TOO_LARGE", "Request too large."),
    429: ("M_LIMIT_EXCEEDED", "Try again later."),
    503: ("M_UNKNOWN", "Service temporarily unavailable."),
}


class Refused(Exception):
    def __init__(self, status):
        self.status = status
        super().__init__(status)


def require(condition, code=400):
    if not condition:
        raise Refused(code)


def encoded(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def decoded(value, size=32, maximum=None):
    limit = maximum or size
    require(type(value) is str and size <= len(value) <= (limit * 4 + 2) // 3
            and re.fullmatch("[A-Za-z0-9_-]+", value))
    try:
        raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except ValueError:
        raise Refused(400) from None
    require(size <= len(raw) <= limit and encoded(raw) == value)
    return raw


def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Repeated field")
    return result


def reject_constant(_value):
    raise ValueError("Numeric constant")


def load_json(data, invalid):
    try:
        result = json.loads(data.decode("utf-8"), object_pairs_hook=unique, parse_constant=reject_constant)
    except (ValueError, UnicodeError, RecursionError):
        raise Refused(invalid) from None
    require(type(result) is dict, invalid)
    return result


def validate(operation, body):
    require(type(body) is dict and operation in FIELDS and set(body) == FIELDS[operation])
    box = decoded(body["mailbox"])
    fields = {"mailbox": box}
    if operation != "send":
        private = decoded(body["read"])
        require(hmac.compare_digest(hashlib.sha256(private).digest(), box), 404)
    if operation in ("provision", "send"):
        access = decoded(body["access"])
        require(access != box and hashlib.sha256(access).digest() != box)
        fields["access"] = access
    if operation == "send":
        fields["id"] = decoded(body["id"], 16)
        fields["data"] = decoded(body["data"], 32, ENVELOPE_BYTES)
    if operation == "ack":
        ids = body["ids"]
        require(type(ids) is list and 1 <= len(ids) <= 32)
        fields["ids"] = [decoded(value, 16) for value in ids]
        require(len(set(fields["ids"])) == len(ids))
    return fields


def private_path(path, directory=False):
    meta = path.lstat()
    if (not (stat.S_ISDIR if directory else stat.S_ISREG)(meta.st_mode)
            or meta.st_uid != os.geteuid() or meta.st_mode & 0o077 or not directory and meta.st_nlink != 1):
        raise ValueError("Expected owner-private storage")


def private_root(path):
    if not path.is_absolute() or path.resolve() != path or path == Path("/"):
        raise ValueError("Expected absolute state directory without links")
    private_path(path, directory=True)


def new_file(path, value):
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as stream:
        stream.write(value)
        stream.flush()
        os.fsync(fd)


class Mailboxes:
    """One private database. No sender column, plaintext owner, access key, token or IP address."""

    @classmethod
    def init(cls, directory):
        private_root(directory)
        path, secret = directory / DATABASE_NAME, directory / SECRET_NAME
        if os.path.lexists(path) or os.path.lexists(secret):
            raise ValueError("State already exists")
        key = secrets.token_bytes(32)
        new_file(secret, key)
        new_file(path, b"")
        with closing(sqlite3.connect(path.as_uri() + "?mode=rw", uri=True)) as db:
            db.executescript("""
                PRAGMA page_size=4096;
                PRAGMA journal_mode=DELETE;
                PRAGMA synchronous=FULL;
                BEGIN IMMEDIATE;
                CREATE TABLE identity (check_value BLOB NOT NULL);
                CREATE TABLE boxes (
                    name BLOB PRIMARY KEY, owner BLOB NOT NULL, device BLOB NOT NULL,
                    access BLOB NOT NULL, expires INTEGER NOT NULL
                ) WITHOUT ROWID;
                CREATE INDEX by_owner ON boxes(owner);
                CREATE INDEX box_expiry ON boxes(expires);
                CREATE TABLE retired (name BLOB PRIMARY KEY, expires INTEGER NOT NULL) WITHOUT ROWID;
                CREATE INDEX retired_expiry ON retired(expires);
                CREATE TABLE packets (
                    seq INTEGER PRIMARY KEY, box BLOB NOT NULL REFERENCES boxes(name) ON DELETE CASCADE,
                    ref BLOB NOT NULL, tag BLOB NOT NULL, payload BLOB, size INTEGER NOT NULL,
                    expires INTEGER NOT NULL, UNIQUE(box, ref)
                );
                CREATE INDEX message_expiry ON packets(expires);
                CREATE INDEX by_box ON packets(box,seq) WHERE size>0;
                CREATE INDEX byte_count ON packets(box,size) WHERE size>0;
            """)
            db.execute("INSERT INTO identity VALUES(?)", (hmac.digest(key, b"sealed-v1-check", "sha256"),))
            db.commit()
        return cls(directory)

    def __init__(self, directory, now=time.time):
        private_root(directory)
        self.now = now
        self.path = directory / DATABASE_NAME
        secret = directory / SECRET_NAME
        private_path(secret)
        self.key = secret.read_bytes()
        if len(self.key) != 32:
            raise ValueError("Invalid private state")
        with self.transaction() as db:
            if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                raise ValueError("Mailbox integrity error")
            if db.execute("PRAGMA foreign_key_check").fetchone():
                raise ValueError("Mailbox relationship error")
            self.purge(db, int(now()))

    @contextmanager
    def transaction(self):
        private_path(self.path)
        with closing(sqlite3.connect(self.path.as_uri() + "?mode=rw", uri=True, timeout=2)) as db:
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("PRAGMA trusted_schema=OFF")
            db.execute("PRAGMA secure_delete=ON")
            db.execute("PRAGMA synchronous=FULL")
            db.execute("PRAGMA max_page_count=16384")
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT check_value FROM identity").fetchall() != [
                    (hmac.digest(self.key, b"sealed-v1-check", "sha256"),)]:
                raise ValueError("Mailbox state does not match key")
            yield db
            db.commit()

    def digest(self, domain, value):
        return hmac.digest(self.key, domain + b"\0" + value, "sha256")

    @staticmethod
    def purge(db, now):
        db.execute("DELETE FROM packets WHERE expires<=?", (now,))
        db.execute("DELETE FROM retired WHERE expires<=?", (now,))
        db.execute("INSERT INTO retired SELECT name, ? FROM boxes WHERE expires<=?", (now + LIFETIME, now))
        db.execute("DELETE FROM boxes WHERE expires<=?", (now,))

    def expire(self):
        with self.transaction() as db:
            self.purge(db, int(self.now()))

    def execute(self, operation, body, user_id=None, device_id=None):
        data = validate(operation, body)
        box = self.digest(b"box", data["mailbox"])
        if operation == "send":
            require(user_id is None and device_id is None)
        else:
            require(user_id and device_id, 401)
            owner = self.digest(b"owner", user_id.encode("utf-8"))
            device = self.digest(b"device", owner + device_id.encode("utf-8"))
        with self.transaction() as db:
            now = int(self.now())
            self.purge(db, now)
            row = db.execute("SELECT owner,device,access,expires FROM boxes WHERE name=?", (box,)).fetchone()
            if operation == "send":
                expected = self.digest(b"access", box + data["access"])
                require(hmac.compare_digest(expected, row[2] if row else bytes(32)) and row, 404)
                self.store(db, box, row[0], data["id"], data["data"], now)
            elif operation == "provision":
                access = self.digest(b"access", box + data["access"])
                if row:
                    require(row[:3] == (owner, device, access), 409)
                else:
                    # A delayed retry must not reopen a mailbox after a successful revocation.
                    require(not db.execute("SELECT 1 FROM retired WHERE name=?", (box,)).fetchone(), 409)
                    require(db.execute("SELECT COUNT(*) FROM retired").fetchone()[0] < TOTAL_RECORDS, 429)
                    require(db.execute("SELECT COUNT(*) FROM boxes WHERE owner=?", (owner,)).fetchone()[0]
                            < OWNER_BOXES and db.execute("SELECT COUNT(*) FROM boxes").fetchone()[0]
                            < TOTAL_BOXES, 429)
                    db.execute("INSERT INTO boxes VALUES(?,?,?,?,?)", (box, owner, device, access, now + INACTIVE))
            elif operation == "revoke" and not row:
                pass  # Idempotent deletion after the last response was lost.
            else:
                require(row and row[:2] == (owner, device), 404)
                if operation == "revoke":
                    db.execute("INSERT INTO retired VALUES(?,?)", (box, now + LIFETIME))
                    db.execute("DELETE FROM boxes WHERE name=?", (box,))
                elif operation == "ack":
                    # Preserve bounded duplicate suppression without retaining acknowledged payloads.
                    db.executemany("UPDATE packets SET payload=NULL,size=0 WHERE box=? AND ref=?",
                                   [(box, ref) for ref in data["ids"]])
                else:
                    if row[3] <= now + INACTIVE - DAY:
                        db.execute("UPDATE boxes SET expires=? WHERE name=?", (now + INACTIVE, box))
                    return self.poll(db, box)
        return {"ok": True}

    def store(self, db, box, owner, ref, payload, now):
        tag = self.digest(b"packet", box + ref + payload)
        past = db.execute("SELECT tag FROM packets WHERE box=? AND ref=?", (box, ref)).fetchone()
        if past:
            require(hmac.compare_digest(tag, past[0]), 409)
            return
        # Count receipts as well as pending data to bound repeated send/ack traffic.
        require(db.execute("SELECT COUNT(*) FROM packets").fetchone()[0] < TOTAL_RECORDS, 429)
        require(db.execute("SELECT COUNT(*) FROM packets WHERE box IN (SELECT name FROM boxes WHERE owner=?)",
                           (owner,)).fetchone()[0] < OWNER_RECORDS, 429)
        require(db.execute("SELECT COUNT(*) FROM packets WHERE box=? AND size>0",
                           (box,)).fetchone()[0] < BOX_ITEMS, 429)
        for query, parameters, count, capacity in [
            ("AND box IN (SELECT name FROM boxes WHERE owner=?)", (owner,), OWNER_ITEMS, OWNER_BYTES),
            ("", (), TOTAL_ITEMS, TOTAL_BYTES),
        ]:
            qty, used = db.execute("SELECT COUNT(*),COALESCE(SUM(size),0) FROM packets WHERE size>0 " + query,
                                   parameters).fetchone()
            require(qty < count and used + len(payload) <= capacity, 429)
        db.execute("INSERT INTO packets(box,ref,tag,payload,size,expires) VALUES(?,?,?,?,?,?)",
                   (box, ref, tag, payload, len(payload), now + LIFETIME))

    @staticmethod
    def poll(db, box):
        result = []
        length = 0
        for ref, packet in db.execute(
                "SELECT ref,payload FROM packets WHERE box=? AND size>0 ORDER BY seq LIMIT 9", (box,)):
            if len(result) == 8 or length + len(packet) > 90 * 1024:
                return {"messages": result, "more": True}
            result.append({"id": encoded(ref), "data": encoded(packet)})
            length += len(packet)
        return {"messages": result, "more": False}


class Matrix:
    """Fixed local auth peer. No DNS lookup for the upstream, redirects, proxies or forwarded client headers."""

    def __init__(self, server_name, port=8008, host="127.0.0.1"):
        if (not server_name or len(server_name) > 253
                or not all(LABEL.fullmatch(label) for label in server_name.split("."))
                or host not in ("127.0.0.1", "::1") or not 1 <= port <= 65535):
            raise ValueError("Expected a local Matrix endpoint and one configured server name")
        self.server_name, self.port, self.host = server_name, port, host

    def _request(self, token, user_id=None):
        headers = {"Host": self.server_name, "Authorization": "Bearer " + token,
                   "CF-Connecting-IP": "127.0.0.1",
                   "Connection": "close", "Accept": "application/json"}
        method, route, payload, maximum = "GET", WHOAMI, None, 4096
        if user_id:
            method, route, maximum = "POST", KEYS, 512 * 1024
            headers["Content-Type"] = "application/json"
            payload = json.dumps({"device_keys": {user_id: []}, "timeout": 5000}).encode("ascii")
        try:
            with closing(http.client.HTTPConnection(self.host, self.port, timeout=6)) as client:
                client.request(method, route, payload, headers)
                with client.getresponse() as response:
                    if response.status in (401, 403, 429):
                        raise Refused(response.status)
                    require(response.status == 200 and response.headers.get_content_type() == "application/json",
                            503)
                    data = response.read(maximum + 1)
                    require(len(data) <= maximum, 503)
                    return load_json(data, 503)
        except (OSError, http.client.HTTPException):
            raise Refused(503) from None

    def authenticate(self, token):
        result = self._request(token)
        user = result.get("user_id")
        device = result.get("device_id")
        require(result.get("is_guest") is False and type(user) is str and type(device) is str
                and re.fullmatch(r"@vx_[a-f0-9]{32}:" + re.escape(self.server_name), user)
                and re.fullmatch(r"[\x21-\x7e]{1,255}", device), 403)
        # Directory access, if enabled, can request only the authenticated account's own keys.
        return user, device, lambda: self._request(token, user)


class Window:
    """One-minute admission budgets. No IP addresses or bearer tokens are recorded."""

    def __init__(self, total, per_owner=0, now=time.monotonic):
        self.limit = total
        self.per_owner = per_owner
        self.now = now
        self.lock = threading.Lock()
        self.end = 0
        self.count = 0
        self.owners = {}

    def expire(self):
        """Drop account digests even if nobody starts the next window."""
        with self.lock:
            if self.now() >= self.end:
                self.owners.clear()
                self.count = 0

    def take(self, owner=None):
        with self.lock:
            now = self.now()
            if now >= self.end:
                self.end, self.count, self.owners = now + 60, 0, {}
            require(self.count < self.limit, 429)
            if self.per_owner:
                n = self.owners.get(owner, 0)
                require(n < self.per_owner, 429)
                self.owners[owner] = n + 1
            self.count += 1


class Application:
    def __init__(self, boxes, matrix, directory=None):
        self.boxes = boxes
        self.matrix = matrix
        self.directory = directory
        self.paths = {SEALED + key: key for key in FIELDS}
        if directory is not None:
            self.paths.update({TRANSPARENCY + "log": "log", TRANSPARENCY + "publish": "publish",
                               TRANSPARENCY + "revoke": "unpublish"})
        bounds = {
            "provision": (128, 32), "send": (600, 0), "poll": (2400, 600),
            "ack": (1200, 240), "revoke": (512, 256), "log": (120, 0),
            "publish": (72, 6), "unpublish": (72, 6),
        }
        self.incoming = {op: Window(total) for op, (total, _) in bounds.items()}
        self.owners = {op: Window(total, each) for op, (total, each) in bounds.items() if each}

    def execute(self, operation, body, authorization):
        if operation in ("send", "log"):
            require(authorization is None)
            user, device, key_query = None, None, None
        else:
            value = TOKEN.fullmatch(authorization or "")
            require(value is not None, 401)
            user, device, key_query = self.matrix.authenticate(value[1])
            self.owners[operation].take(self.boxes.digest(b"account-limit", user.encode("utf-8")))
        if operation in FIELDS:
            return 200, self.boxes.execute(operation, body, user, device)
        require(self.directory is not None and body == {})
        try:
            return self.directory.execute("revoke" if operation == "unpublish" else operation, user, device, key_query)
        except ValueError:
            raise Refused(400) from None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *_args):
        pass

    def handle_expect_100(self):
        self.error(400)
        return False

    def send_error(self, code, message=None, explain=None):
        self.error(code if code in ERRORS else 400)

    def error(self, code):
        if code not in ERRORS:
            code = 503
        kind, reason = ERRORS[code]
        self.reply(code, {"errcode": kind, "error": reason})

    def reply(self, code, result):
        data = json.dumps(result, separators=(",", ":"), allow_nan=False).encode("utf-8")
        require(len(data) <= MAX_RESPONSE_BYTES, 503)
        self.close_connection = True
        self.send_response_only(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "private, no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        if code == 429:
            self.send_header("Retry-After", "60")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def field(self, name):
        values = self.headers.get_all(name) or []
        require(len(values) < 2)
        return values[0] if values else None

    def dispatch(self):
        require(self.request_version in ("HTTP/1.0", "HTTP/1.1")
                and self.requestline == f"{self.command} {self.path} {self.request_version}")
        for field in ("Cookie", "Cookie2", "Proxy-Authorization", "Transfer-Encoding", "Expect", "Content-Encoding"):
            require(self.field(field) is None)
        auth = self.field("Authorization")
        length = self.field("Content-Length")
        if self.command == "GET":
            require(self.path == SEALED + "health", 404)
            require(length in (None, "0") and auth is None)
            return 200, {"version": 1}
        app = self.server.app
        operation = app.paths.get(self.path)
        require(operation is not None, 404)
        app.incoming[operation].take()
        require(re.fullmatch(r'application/json(?:\s*;\s*charset=utf-8)?', (self.field("Content-Type") or "").lower()))
        require(length and re.fullmatch(r"[1-9][0-9]{0,6}", length))
        size = int(length)
        require(size <= (MAX_REQUEST_BYTES if operation == "send" else 2048), 413)
        raw = self.rfile.read(size)
        require(len(raw) == size)
        body = load_json(raw, 400)
        return app.execute(operation, body, auth)

    def do_POST(self):
        try:
            status, result = self.dispatch()
            require(type(status) is int and (status == 200 or status in ERRORS) and type(result) is dict, 503)
            self.reply(status, result)
        except Refused as failure:
            self.error(failure.status)
        except Exception:
            self.error(503)

    do_GET = do_POST


class Server(ThreadingHTTPServer):
    """One bounded request per connection. Idle capacity is not multiplied by keep-alive."""

    daemon_threads = False
    allow_reuse_port = False
    allow_reuse_address = False
    request_queue_size = 24

    def __init__(self, app, port):
        address = port if self.address_family == socket.AF_UNIX else ("127.0.0.1", port)
        self.app = app
        self.workers = threading.BoundedSemaphore(16)
        self.next_budget_expiry = time.monotonic() + 1
        self.next_expiry = time.monotonic() + 60
        super().__init__(address, Handler)

    def process_request(self, request, client_address):
        if not self.workers.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            request.settimeout(8)
            super().process_request(request, client_address)
        except BaseException:
            self.workers.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.workers.release()

    def handle_error(self, request, client_address):
        # A malformed request or disconnected client never produces an address or traceback in service logs.
        pass

    def service_actions(self):
        if time.monotonic() >= self.next_budget_expiry:
            for budget in self.app.owners.values():
                budget.expire()
            self.next_budget_expiry = time.monotonic() + 1
        if time.monotonic() >= self.next_expiry:
            self.app.boxes.expire()
            self.next_expiry = time.monotonic() + 60


class UnixServer(Server):
    address_family = socket.AF_UNIX

    def __init__(self, app, path):
        private_root(path.parent)
        if path.name in ("", ".", "..") or len(os.fsencode(path)) > 107:
            raise ValueError("Invalid socket path")
        self.path = path
        self.created = None
        super().__init__(app, str(path))

    def server_bind(self):
        if os.path.lexists(self.path):
            old = self.path.lstat()
            if (not stat.S_ISSOCK(old.st_mode) or old.st_nlink != 1 or old.st_uid != os.geteuid()
                    or stat.S_IMODE(old.st_mode) != 0o600):
                raise ValueError("Unsafe socket path")
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as probe:
                probe.settimeout(1)
                try:
                    probe.connect(str(self.path))
                except ConnectionRefusedError:
                    if not os.path.samestat(old, self.path.lstat()):
                        raise ValueError("Socket changed")
                    self.path.unlink()
                else:
                    raise ValueError("Socket in use")
        mask = os.umask(0o177)
        try:
            socketserver.TCPServer.server_bind(self)
        finally:
            os.umask(mask)
        self.created = self.path.lstat()
        if stat.S_IMODE(self.created.st_mode) != 0o600:
            raise ValueError("Unsafe socket permissions")

    def server_close(self):
        super().server_close()
        if self.created:
            if os.path.lexists(self.path) and os.path.samestat(self.created, self.path.lstat()):
                self.path.unlink()
            self.created = None


def stopping(_signum, _frame):
    raise KeyboardInterrupt


def self_test(unix=True):
    """Run against an ephemeral auth peer and test directory, with no production configuration."""
    from tempfile import TemporaryDirectory

    domain = "mailbox.example.test"
    first, second = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
    identities = {first: "FIRST", second: "SECOND"}
    queries = []

    class LoopbackPeer(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_GET(self):
            queries.append(self.path)
            token = self.headers.get("Authorization", "").removeprefix("Bearer ")
            if (self.path != WHOAMI or self.headers.get("CF-Connecting-IP") != "127.0.0.1"
                    or self.headers.get("Host") != domain or token not in identities):
                self.send_error(401)
                return
            data = json.dumps({"user_id": "@vx_" + "a" * 32 + ":" + domain, "device_id": identities[token],
                               "is_guest": False}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    @contextmanager
    def running(service):
        with service:
            thread = threading.Thread(target=service.serve_forever, args=(0.05,))
            thread.start()
            try:
                yield service
            finally:
                service.shutdown()
                thread.join()

    def verify(ok):
        if not ok:
            raise RuntimeError("Local delivery check failed")

    def call(service, operation, expected, body=None, token=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        raw = json.dumps(body).encode() if body is not None else None
        with closing(http.client.HTTPConnection("127.0.0.1", 1, timeout=5)) as client:
            if service.address_family == socket.AF_UNIX:
                client.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                client.sock.settimeout(5)
                client.sock.connect(service.server_address)
            else:
                client.port = service.server_port
            client.request("GET" if raw is None else "POST", SEALED + operation, raw, headers)
            with client.getresponse() as response:
                verify(response.status == expected and "no-store" in response.headers["Cache-Control"])
                return json.loads(response.read())

    with TemporaryDirectory() as temporary, running(ThreadingHTTPServer(("127.0.0.1", 0), LoopbackPeer)) as auth:
        state = Path(temporary).resolve()
        app = Application(Mailboxes.init(state), Matrix(domain, auth.server_port))
        target = state / "test.sock"
        for use_unix in ([False, True] if unix else [False]):
            read = secrets.token_bytes(32)
            owner = {"mailbox": encoded(hashlib.sha256(read).digest()), "read": encoded(read)}
            access = secrets.token_urlsafe(32)
            share = {"mailbox": owner["mailbox"], "access": access}
            create = dict(owner, access=access)
            message = {"id": secrets.token_urlsafe(16), "data": secrets.token_urlsafe(80)}
            delivery = {**share, **message}
            with running(UnixServer(app, target) if use_unix else Server(app, 0)) as server:
                verify(call(server, "health", 200) == {"version": 1})
                call(server, "provision", 401, create)
                call(server, "provision", 200, create, first)
                before = len(queries)
                call(server, "send", 400, delivery, first)
                call(server, "send", 404, dict(delivery, access=secrets.token_urlsafe(32)))
                call(server, "send", 200, delivery)
                call(server, "send", 200, delivery)
                verify(len(queries) == before)
                call(server, "poll", 404, owner, second)
                verify(call(server, "poll", 200, owner, first) == {"messages": [message], "more": False})
                call(server, "ack", 200, dict(owner, ids=[message["id"]]), first)
                call(server, "send", 200, delivery)
                verify(call(server, "poll", 200, owner, first) == {"messages": [], "more": False})
                call(server, "revoke", 200, owner, first)
                call(server, "send", 404, delivery)
                call(server, "provision", 409, create, first)
                verify(all(path == WHOAMI for path in queries))
            verify(not os.path.lexists(target))
        verify(not any(x.encode() in app.boxes.path.read_bytes() for x in
                       (first, second, owner["read"], owner["mailbox"], access)))
    verify(not state.exists())
    print("PASS local owner authentication, credential-free delivery, device isolation, retry, ack and revocation")
    if unix:
        print("PASS private Unix socket, local proxy headers and socket cleanup")


def start():
    if len(sys.argv) == 2 and sys.argv[1] in ("--self-test", "--self-test-loopback"):
        return self_test(sys.argv[1] == "--self-test")
    parser = argparse.ArgumentParser(description="Local private delivery service for Vellivex Messenger")
    parser.add_argument("--server-name", required=True)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--matrix-port", type=int, default=8008)
    parser.add_argument("--matrix-host", choices=("127.0.0.1", "::1"), default="127.0.0.1")
    endpoint = parser.add_mutually_exclusive_group()
    endpoint.add_argument("--listen-port", type=int)
    endpoint.add_argument("--unix-socket", type=Path)
    parser.add_argument("--directory", action="store_true", help="Also serve key transparency")
    parser.add_argument("--init", action="store_true", help="Create new state and exit")
    options = parser.parse_args()
    os.umask(0o077)
    matrix = Matrix(options.server_name, options.matrix_port, options.matrix_host)
    port = options.listen_port if options.listen_port is not None else 8093
    if not options.unix_socket and (port == options.matrix_port or not 1 <= port <= 65535):
        raise ValueError("Choose distinct local service and Matrix ports")
    state = options.state_dir
    private_root(state)
    directory = None
    if options.directory:
        # The code directory must be owned by the operator and read-only to the service.
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        from vellivex_transparency import Directory
    if options.init:
        Mailboxes.init(state)
        if options.directory:
            print(Directory.init(state, options.server_name), flush=True)
        return
    if options.directory:
        directory = Directory(state, options.server_name)
    app = Application(Mailboxes(state), matrix, directory)
    server = UnixServer(app, options.unix_socket) if options.unix_socket else Server(app, port)
    with server:
        signal.signal(signal.SIGTERM, stopping)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    try:
        start()
    except Exception:
        sys.exit("Private delivery unavailable. Check service configuration and private state.")
