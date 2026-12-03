# SPDX-License-Identifier: GPL-3.0-or-later
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from dataclasses import replace
from pathlib import Path
import sqlite3
import sys
from tempfile import TemporaryDirectory
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from synapse.api.errors import SynapseError
from vellivex_media_budget import BLOCK, DAY, DailyLimit, MediaBudget, MediaLimits, StorageLimit, register_media_budget


class MediaBudgetTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.media = self.root / "media"
        self.media.mkdir()
        self.database = self.root / "media-budget.sqlite"
        self.now = DAY
        self.free = 1024 * 1024 * 1024
        self.limits = MediaLimits(upload=BLOCK * 2, owner_day=BLOCK * 2, global_day=BLOCK * 3,
                                  lifetime=BLOCK * 4, disk_floor=BLOCK * 10)
        self.alice = "@fictional-alice:example.test"
        self.bob = "@fictional-bob:example.test"

    def budget(self, **limits):
        return MediaBudget(self.database, self.media, b"i" * 32, limits=replace(self.limits, **limits),
                           clock=lambda: self.now, disk_usage=lambda _: SimpleNamespace(free=self.free))

    def test_each_admission_charges_rounded_bytes_and_retains_no_identifiers(self):
        budget = self.budget()
        for bad_size in (0, -1, True, self.limits.upload + 1):
            self.assertFalse(budget.reserve(self.alice, bad_size))
        self.assertFalse(budget.reserve("not-a-user", 1))
        self.assertFalse(self.database.exists())
        self.assertTrue(budget.reserve(self.alice, 1))
        self.assertTrue(budget.reserve(self.alice, 1))
        with self.assertRaises(DailyLimit):
            budget.reserve(self.alice, 1)
        self.assertTrue(budget.reserve(self.bob, 1))
        with self.assertRaises(DailyLimit):
            budget.reserve(self.bob, 1)
        with closing(sqlite3.connect(self.database)) as db:
            rows = db.execute("SELECT owner,size FROM day ORDER BY rowid").fetchall()
        self.assertEqual([size for _, size in rows], [BLOCK] * 3)
        self.assertEqual(rows[0][0], rows[1][0])
        self.assertNotEqual(rows[0][0], rows[2][0])
        self.assertEqual(len(rows[0][0]), 32)
        self.assertNotIn(self.alice.encode(), self.database.read_bytes())
        self.assertEqual(self.database.stat().st_mode & 0o777, 0o600)

    def test_rolling_limits_cross_midnight_and_lifetime_survives_prune_and_restart(self):
        self.now = 2 * DAY - 1
        self.assertTrue(self.budget().reserve(self.alice, 2 * BLOCK))
        self.now += 2
        with self.assertRaises(DailyLimit):
            self.budget().reserve(self.alice, 1)
        self.now += DAY
        self.budget().prune()
        with closing(sqlite3.connect(self.database)) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM day").fetchone()[0], 0)
        self.assertTrue(self.budget().reserve(self.alice, 2 * BLOCK))
        self.now += DAY
        with self.assertRaises(StorageLimit):
            self.budget().reserve(self.bob, 1)

    def test_first_start_seeds_existing_media_once(self):
        old = self.media / "local_content" / "old"
        old.parent.mkdir()
        old.write_bytes(b"x" * (BLOCK + 1))
        self.assertTrue(self.budget().reserve(self.alice, 1))
        old.unlink()
        self.assertTrue(self.budget().reserve(self.alice, 1))
        with self.assertRaises(StorageLimit):
            self.budget().reserve(self.bob, 1)

    def test_disk_floor_includes_inflight_requests_and_denial_never_charges(self):
        self.free = self.limits.disk_floor + BLOCK
        budget = self.budget()
        self.assertTrue(budget.reserve(self.alice, 1))
        with self.assertRaises(StorageLimit):
            budget.reserve(self.bob, 1)
        self.free += BLOCK
        self.assertTrue(budget.reserve(self.bob, 1))
        with closing(sqlite3.connect(self.database)) as db:
            self.assertEqual(db.execute("SELECT reserved FROM budget").fetchone()[0], 2 * BLOCK)

    def test_concurrent_independent_connections_cannot_overspend(self):
        barrier = threading.Barrier(8)

        def attempt(index):
            budget = self.budget()
            barrier.wait(timeout=5)
            try:
                return budget.reserve(f"@member{index}:example.test", 1)
            except DailyLimit:
                return False

        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(attempt, range(8)))
        self.assertEqual(sum(results), 3)

    def test_invalid_store_never_grants_uploads_or_discards_existing_media(self):
        symlink = self.media / "external"
        symlink.symlink_to(self.root)
        with self.assertRaises(OSError):
            self.budget().reserve(self.alice, 1)
        symlink.unlink()
        budget = self.budget()
        self.assertTrue(budget.reserve(self.alice, 1))
        self.database.unlink()
        with self.assertRaises(sqlite3.Error):
            budget.reserve(self.alice, 1)
        self.database.write_bytes(b"not a database")
        self.database.chmod(0o600)
        with self.assertRaises(sqlite3.Error):
            self.budget().reserve(self.alice, 1)

    async def test_pinned_synapse_callback_fails_closed_and_maps_limits(self):
        async def dispatch(fn, *args):
            return fn(*args)
        api = SimpleNamespace(
            _hs=SimpleNamespace(config=SimpleNamespace(media=SimpleNamespace(media_store_path=self.media))),
            defer_to_thread=AsyncMock(side_effect=dispatch), register_media_repository_callbacks=Mock(),
            looping_background_call=Mock(),
        )
        register_media_budget(SimpleNamespace(api=api, state=SimpleNamespace(database=self.root / "email.sqlite",
                                                                             identity_secret=b"i" * 32)))
        callback = api.register_media_repository_callbacks.call_args.kwargs["is_user_allowed_to_upload_media_of_size"]
        self.assertFalse(await callback(self.alice, 0))
        for error, expected in ((DailyLimit(), 429), (StorageLimit(), 503), (sqlite3.DatabaseError(), 503),
                                (PermissionError(), 503)):
            api.defer_to_thread.side_effect = error
            with self.assertRaises(SynapseError) as result:
                await callback(self.alice, 1)
            self.assertEqual(result.exception.code, expected)
        api.looping_background_call.assert_called_once()
