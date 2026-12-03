# SPDX-License-Identifier: GPL-3.0-or-later
"""Conservative, persistent admission for authenticated Synapse media uploads."""

from contextlib import closing
from dataclasses import dataclass
import hmac
import logging
import os
from pathlib import Path
import shutil
import sqlite3
import stat
import threading
import time

from synapse.api.errors import Codes, SynapseError

MIB = 1024 * 1024
DAY = 24 * 60 * 60
BLOCK = 4096
logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class MediaLimits:
    upload: int = 12 * MIB
    owner_day: int = 20 * MIB
    global_day: int = 100 * MIB
    lifetime: int = 512 * MIB
    disk_floor: int = 1024 * MIB


def allocation(size):
    return max(BLOCK, (size + BLOCK - 1) // BLOCK * BLOCK)


class DailyLimit(Exception):
    pass


class StorageLimit(Exception):
    pass


class MediaBudget:
    def __init__(self, database: Path, media: Path, secret: bytes, *, limits=MediaLimits(),
                 clock=time.time, disk_usage=shutil.disk_usage):
        self.database = database.absolute()
        self.media = media
        self.secret = secret
        self.limits = limits
        self.clock = clock
        self.disk_usage = disk_usage
        self._ready = False
        self._init_lock = threading.Lock()

    def _db(self):
        # After initialization, disappearance of the ledger stops uploads until operator recovery.
        return sqlite3.connect(self.database.as_uri() + "?mode=rw", uri=True, timeout=3)

    def _existing_media(self):
        """Charge existing files when adopting a legacy store or restoring an older backup."""
        total = 0
        seen = 0
        pending = [self.media]
        while pending:
            directory = pending.pop()
            if not stat.S_ISDIR(directory.lstat().st_mode):
                raise OSError("Expected media directory")
            with os.scandir(directory) as entries:
                for entry in entries:
                    seen += 1
                    if seen > 200_000:
                        return self.limits.lifetime
                    metadata = entry.stat(follow_symlinks=False)
                    if stat.S_ISDIR(metadata.st_mode):
                        pending.append(Path(entry.path))
                    elif stat.S_ISREG(metadata.st_mode):
                        total += max(allocation(metadata.st_size), metadata.st_blocks * 512)
                        if total >= self.limits.lifetime:
                            return self.limits.lifetime
                    else:
                        raise OSError("Unexpected media store entry")
        return total

    def _initialize(self):
        with self._init_lock:
            if self._ready:
                return
            directory = self.database.parent.lstat()
            if not stat.S_ISDIR(directory.st_mode) or directory.st_mode & 0o077 or directory.st_uid != os.geteuid():
                raise PermissionError("Expected private media ledger directory")
            fd = os.open(self.database, os.O_CREAT | os.O_NOFOLLOW | os.O_RDWR | os.O_NONBLOCK, 0o600)
            try:
                metadata = os.fstat(fd)
                if (not stat.S_ISREG(metadata.st_mode) or metadata.st_mode & 0o077 or
                        metadata.st_nlink != 1 or metadata.st_uid != os.geteuid()):
                    raise PermissionError("Expected private regular media ledger")
            finally:
                os.close(fd)
            with closing(self._db()) as db, db:
                db.execute("BEGIN IMMEDIATE")
                version = db.execute("PRAGMA user_version").fetchone()[0]
                if version == 0:
                    # No IF NOT EXISTS: an inconsistent or foreign database must not reset reservations.
                    db.execute("CREATE TABLE budget (id INTEGER PRIMARY KEY CHECK(id=1), "
                               "reserved INTEGER NOT NULL CHECK(reserved >= 0))")
                    db.execute("CREATE TABLE day (at INTEGER NOT NULL, owner BLOB NOT NULL, size INTEGER NOT NULL)")
                    db.execute("CREATE INDEX budget_day_at ON day(at)")
                    db.execute("CREATE INDEX budget_day_owner_at ON day(owner, at)")
                    db.execute("INSERT INTO budget VALUES(1, ?)", (self._existing_media(),))
                    db.execute("PRAGMA user_version=1")
                elif version != 1:
                    raise sqlite3.DatabaseError("Invalid media ledger version")
            self._ready = True

    @staticmethod
    def _prune(db, cutoff):
        db.execute("DELETE FROM day WHERE rowid IN "
                   "(SELECT rowid FROM day WHERE at <= ? ORDER BY at LIMIT 256)", (cutoff,))

    def reserve(self, owner: str, size: int) -> bool:
        if (type(size) is not int or not 0 < size <= self.limits.upload or
                not isinstance(owner, str) or not owner.startswith("@") or ":" not in owner or len(owner) > 255):
            return False
        self._initialize()
        tag = hmac.digest(self.secret, b"vellivex-media-budget-v1\0" + owner.encode("utf-8"), "sha256")
        charge = allocation(size)
        with closing(self._db()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            now = int(self.clock())
            cutoff = now - DAY
            self._prune(db, cutoff)
            used = db.execute("SELECT reserved FROM budget WHERE id=1").fetchone()
            if used is None or type(used[0]) is not int or used[0] < 0:
                raise sqlite3.DatabaseError("Incomplete media ledger")
            if used[0] + charge > self.limits.lifetime:
                raise StorageLimit
            daily = db.execute("SELECT COALESCE(SUM(size), 0) FROM day WHERE at > ?", (cutoff,)).fetchone()[0]
            owner_daily = db.execute("SELECT COALESCE(SUM(size), 0) FROM day WHERE owner=? AND at > ?",
                                     (tag, cutoff)).fetchone()[0]
            if daily + charge > self.limits.global_day or owner_daily + charge > self.limits.owner_day:
                raise DailyLimit
            # Include recent reservations as possibly in flight, even if already reflected in free space.
            if self.disk_usage(self.media).free < self.limits.disk_floor + daily + charge:
                raise StorageLimit
            db.execute("UPDATE budget SET reserved=reserved+? WHERE id=1", (charge,))
            db.execute("INSERT INTO day VALUES(?, ?, ?)", (now, tag, charge))
        # Synapse supplies no request ID or completion callback. Failed uploads and retries keep their charge.
        return True

    def prune(self):
        if self.database.exists():
            self._initialize()
            with closing(self._db()) as db, db:
                self._prune(db, int(self.clock()) - DAY)


def register_media_budget(module):
    # Pinned Synapse 1.165 exposes the upload callback publicly, and its configured media path on the homeserver.
    api = module.api
    media = Path(api._hs.config.media.media_store_path)
    budget = MediaBudget(module.state.database.with_name("media-budget.sqlite"), media, module.state.identity_secret)

    async def admit_media(user_id, size):
        try:
            return await api.defer_to_thread(budget.reserve, user_id, size)
        except DailyLimit:
            raise SynapseError(429, "Messenger has reached its daily attachment allowance.", Codes.LIMIT_EXCEEDED) from None
        except (StorageLimit, OSError, sqlite3.Error):
            raise SynapseError(503, "Attachment storage is unavailable.") from None

    async def prune():
        try:
            await api.defer_to_thread(budget.prune)
        except (OSError, sqlite3.Error):
            logger.warning("Messenger could not prune the media budget ledger")

    api.register_media_repository_callbacks(is_user_allowed_to_upload_media_of_size=admit_media)
    api.looping_background_call(prune, 60_000, desc="vellivex_media_budget_expiry")
