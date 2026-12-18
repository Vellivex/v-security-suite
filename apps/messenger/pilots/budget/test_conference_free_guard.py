# SPDX-License-Identifier: GPL-3.0-or-later
"""Fictional observations only. Temporary journals stay inside this test directory."""
from concurrent.futures import ThreadPoolExecutor
import datetime as dt
import io
import json
from unittest.mock import patch
from pathlib import Path
import tempfile
import unittest

import conference_free_guard as guard


START = int(dt.datetime(2026, 11, 8, 15, 0, tzinfo=dt.timezone.utc).timestamp())
LOAD = dict(seconds=10, audio_kbps=40, video_kbps=400, signalling_kbps=16, overhead_percent=25)
GIB = 1 << 30


def evidence(at):
    return dict(existing_stockholm_host=True, verified_no_charge_plan=True,
                no_paid_services_or_paths=True, no_billable_cpu_burst=True,
                verified_spare_cpu_memory=True, shared_meter_proven=True,
                automatic_cutoff_proven=True, no_unmetered_fallback=True,
                media_rate_limits_proven=True, observed_at=at, month=guard.utc_month(at),
                free_until=at + 3600, free_bytes=4*GIB, shared_used_bytes=GIB,
                reserve_bytes=GIB, external_grants=0, other_active_rooms=0,
                room_limit=1, seat_limit=20, tested_seats=20,
                available_relay_allocations=40, tested_relay_peak=40,
                tested_combined_bps=750_000_000, approved_bytes=GIB,
                covered_routes=["signalling", "sfu", "turn"])


def batch(**values):
    return {**dict.fromkeys(guard.COUNTERS, 0), **values}


class FreeTrial(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent)
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.snapshot = evidence(START)
        self.previous = dict(self.snapshot, observed_at=START-2)
        self.clock = START
        self.tick = 1_000.0

    def assess(self, load=LOAD, **changes):
        return guard.assess({**self.previous, **changes}, {**self.snapshot, **changes}, load, START)

    def trial(self, **kwargs):
        return guard.Trial(self.root, self.previous, self.snapshot, LOAD, wall=lambda: self.clock,
                           elapsed=lambda: self.tick, **kwargs)

    def test_worst_case_fan_out_and_triple_media_accounting(self):
        result = self.assess()
        self.assertFalse(result["live_enabled"])
        # 20 senders x 20 legs x 440 kbit/s x 10 seconds with 25% allowance.
        self.assertEqual(result["projected_bytes"], 275_000_000 * 3 + 1_000_000)
        self.assertEqual(result["required_bps"], 660_800_000)
        self.assertEqual(result["ceiling"], GIB)

    def test_missing_unknown_or_extra_values_never_authorise(self):
        for field in self.snapshot:
            for bad in ({k: v for k, v in self.snapshot.items() if k != field},
                        {**self.snapshot, field: None}):
                with self.subTest(field=field), self.assertRaises(guard.Denied):
                    guard.assess(self.previous, bad, LOAD, START)
        for key in guard.REQUIRED:
            for value in (False, 1, "true"):
                with self.subTest(field=key, value=value), self.assertRaises(guard.Denied):
                    self.assess(**{key: value})
        with self.assertRaises(guard.Denied):
            self.assess(optional=True)

    def test_free_reserve_and_aggregate_double_headroom(self):
        for change in (dict(free_bytes=4*GIB-1), dict(reserve_bytes=0), dict(shared_used_bytes=-1),
                       dict(approved_bytes=825_999_999), dict(approved_bytes=GIB+1),
                       dict(external_grants=1), dict(external_grants=False),
                       dict(other_active_rooms=1), dict(room_limit=6), dict(seat_limit=21),
                       dict(tested_seats=19), dict(tested_combined_bps=660_799_999),
                       dict(available_relay_allocations=8), dict(available_relay_allocations=39),
                       dict(tested_relay_peak=19), dict(covered_routes=["sfu", "signalling"]),
                       dict(covered_routes=["sfu", "sfu", "turn"])):
            with self.subTest(change=change), self.assertRaises(guard.Denied):
                self.assess(**change)
        with self.assertRaises(guard.Denied):
            self.assess(load={**LOAD, "seconds": 600})

    def test_invalid_load_cannot_understate_video_or_overheads(self):
        for change in (dict(seconds=0), dict(seconds=True), dict(audio_kbps=0), dict(video_kbps=0),
                       dict(signalling_kbps=0), dict(overhead_percent=24), dict(remote_videos=1)):
            with self.subTest(change=change), self.assertRaises(guard.Denied):
                self.assess(load={**LOAD, **change})

    def test_stale_future_unknown_or_changed_evidence(self):
        for stale in (START-31, START, START+2):
            with self.subTest(stale=stale), self.assertRaises(guard.Denied):
                guard.assess(dict(self.previous, observed_at=stale), self.snapshot, LOAD, START)
        for change in (dict(month="2026-12"), dict(free_until=START), dict(free_until=START+10),
                       dict(observed_at=START+1), dict(shared_used_bytes=GIB+1),
                       dict(shared_used_bytes=GIB-1), dict(approved_bytes=GIB-1)):
            with self.subTest(change=change), self.assertRaises(guard.Denied):
                guard.assess(self.previous, {**self.snapshot, **change}, LOAD, START)
        with self.assertRaises(guard.Denied):
            self.assess(free_until=START+10)
        boundary = int(dt.datetime(2026, 12, 1, tzinfo=dt.timezone.utc).timestamp()) - 10
        sample = evidence(boundary)
        with self.assertRaises(guard.Denied):
            guard.assess(dict(sample, observed_at=boundary-1), sample, LOAD, boundary)

    def test_grant_cannot_be_spent_after_a_fork(self):
        trial = self.trial()
        with patch.object(guard.os, "getpid", return_value=-1):
            with self.assertRaises(guard.Denied):
                trial.account(self.snapshot, batch(turn_tx=1))

    def test_identical_replacement_receipt_is_a_failure(self):
        trial = self.trial()
        receipt = next(self.root.iterdir())
        replacement = self.root / "replacement"
        replacement.write_bytes(receipt.read_bytes())
        replacement.chmod(0o600)
        replacement.replace(receipt)
        with self.assertRaises(guard.Denied):
            trial.account(self.snapshot, batch(turn_tx=1))

    def test_slow_storage_cannot_spend_past_deadline(self):
        trial = self.trial()
        original = guard.os.read
        def slow_read(*args):
            self.clock += 10
            self.tick += 10
            return original(*args)
        with patch.object(guard.os, "read", side_effect=slow_read):
            with self.assertRaises(guard.Denied):
                trial.account(self.snapshot, batch(turn_tx=1))

    def test_monitoring_lapse_cannot_be_healed_with_a_fresh_sample(self):
        quiet = dict(LOAD, seconds=60, video_kbps=20, audio_kbps=20)
        trial = guard.Trial(self.root, self.previous, self.snapshot, quiet, wall=lambda: self.clock,
                            elapsed=lambda: self.tick)
        self.clock += 31
        self.tick += 31
        with self.assertRaises(guard.Denied):
            trial.account(dict(self.snapshot, observed_at=self.clock), batch(turn_tx=1))

    def test_stale_observation_blocks_an_otherwise_live_window(self):
        quiet = dict(LOAD, seconds=60, video_kbps=20, audio_kbps=20)
        trial = guard.Trial(self.root, self.previous, self.snapshot, quiet, wall=lambda: self.clock,
                            elapsed=lambda: self.tick)
        self.clock += 31
        self.tick += 31
        with self.assertRaises(guard.Denied):
            trial.account(self.snapshot, batch(sfu_tx=1))

    def test_fresh_unchanged_observations_extend_neither_grant_nor_deadline(self):
        quiet = dict(LOAD, seconds=60, video_kbps=20, audio_kbps=20)
        trial = guard.Trial(self.root, self.previous, self.snapshot, quiet, wall=lambda: self.clock,
                            elapsed=lambda: self.tick)
        for n in (1, 2):
            self.clock += 22
            self.tick += 22
            snapshot = dict(self.snapshot, observed_at=self.clock)
            self.assertEqual(trial.account(snapshot, batch(turn_tx=3)), GIB-3*n)
        self.clock += 16
        self.tick += 16
        with self.assertRaises(guard.Denied):
            trial.account(dict(self.snapshot, observed_at=self.clock), batch())

    def test_failed_journal_flush_withholds_and_burns_month(self):
        with patch.object(guard.os, "fsync", side_effect=OSError("synthetic storage outage")):
            with self.assertRaises(guard.Denied):
                self.trial()
        with self.assertRaises(guard.Denied):
            self.trial()

    def test_missing_receipt_closes_current_trial(self):
        trial = self.trial()
        next(self.root.iterdir()).unlink()
        with self.assertRaises(guard.Denied):
            trial.account(self.snapshot, batch(turn_tx=1))

    def test_json_preview_is_not_a_grant_and_rejects_ambiguous_fields(self):
        raw = json.dumps(dict(baseline=self.previous, current=self.snapshot, load=LOAD)).encode()
        result = guard.preview(io.BytesIO(raw), START)
        self.assertFalse(result["reserved"])
        self.assertFalse(result["live_enabled"])
        self.assertNotIn("observation_hash", result)
        self.assertEqual(list(self.root.iterdir()), [])
        for invalid in (b"{}", raw.replace(b'"seconds": 10', b'"seconds": 9, "seconds": 10'),
                        b" " * 65537 + raw):
            with self.assertRaises(guard.Denied):
                guard.preview(io.BytesIO(invalid), START)

    def test_all_paths_share_a_single_byte_ceiling(self):
        trial = self.trial()
        counts = batch(sfu_rx=1, sfu_tx=2, turn_rx=3, turn_tx=4, signalling_rx=5, signalling_tx=6)
        self.assertEqual(trial.account(self.snapshot, counts), GIB - 21)
        self.assertEqual(trial.account(self.snapshot, batch(turn_tx=GIB-21)), 0)
        with self.assertRaises(guard.Denied):
            trial.account(self.snapshot, batch(sfu_tx=1))

    def test_overshoot_or_incomplete_meter_stops_every_path(self):
        for bad in (batch(turn_rx=GIB, sfu_tx=1), batch(sfu_tx=-1), batch(turn_tx=False),
                    batch(other=0), {"sfu_tx": 40, "sfu_rx": 12}):
            with self.subTest(bad=bad), tempfile.TemporaryDirectory(dir=self.root) as folder:
                trial = guard.Trial(folder, self.previous, self.snapshot, LOAD,
                                    wall=lambda: START, elapsed=lambda: 1)
                with self.assertRaises(guard.Denied):
                    trial.account(self.snapshot, bad)
                with self.assertRaises(guard.Denied):
                    trial.account(self.snapshot, batch(sfu_tx=1))

    def test_change_after_reservation_irreversibly_closes(self):
        for changes in (dict(shared_used_bytes=GIB+1), dict(external_grants=1), dict(observed_at=START-1),
                        dict(covered_routes=["sfu", "signalling"]), dict(available_relay_allocations=8),
                        dict(tested_combined_bps=1), dict(no_paid_services_or_paths=False)):
            with self.subTest(changes=changes), tempfile.TemporaryDirectory(dir=self.root) as folder:
                trial = guard.Trial(folder, self.previous, self.snapshot, LOAD, wall=lambda: START,
                                    elapsed=lambda: 1)
                with self.assertRaises(guard.Denied):
                    trial.account({**self.snapshot, **changes}, batch())
                with self.assertRaises(guard.Denied):
                    trial.account(self.snapshot, batch())

    def test_wall_and_elapsed_deadlines_expire_independently(self):
        for wall, tick in ((10, 9), (9, 10), (-1, 1), (1, -1), (6, 1)):
            with self.subTest(wall=wall, tick=tick), tempfile.TemporaryDirectory(dir=self.root) as folder:
                self.clock, self.tick = START, 5.0
                trial = guard.Trial(folder, self.previous, self.snapshot, LOAD, wall=lambda: self.clock,
                                    elapsed=lambda: self.tick)
                self.clock += wall
                self.tick += tick
                with self.assertRaises(guard.Denied):
                    trial.account(self.snapshot, batch(sfu_tx=1))

    def test_drift_or_missing_journal_stops_reuse(self):
        trial = self.trial()
        receipt = next(self.root.iterdir())
        receipt.write_text("incomplete")
        with self.assertRaises(guard.Denied):
            trial.account(self.snapshot, batch())
        with self.assertRaises(guard.Denied):
            self.trial()

    def test_unsafe_journal_permissions_and_symlinks(self):
        self.root.chmod(0o755)
        with self.assertRaises(guard.Denied):
            self.trial()
        self.root.chmod(0o700)
        (self.root / "2026-11.reserved").symlink_to(self.root / "unwritten")
        with self.assertRaises(guard.Denied):
            self.trial()
        self.assertFalse((self.root / "unwritten").exists())

    def test_one_winner_per_month_no_refunds_or_reissue_after_restart(self):
        def compete(_):
            try:
                trial = self.trial()
                trial.close()
                return True
            except guard.Denied:
                return False
        with ThreadPoolExecutor(max_workers=4) as workers:
            self.assertEqual(sum(workers.map(compete, range(12))), 1)
        with self.assertRaises(guard.Denied):
            self.trial()

    def test_simultaneous_batches_cannot_exceed_grant(self):
        trial = self.trial()
        def spend(_):
            try:
                trial.account(self.snapshot, batch(turn_tx=GIB//4))
                return True
            except guard.Denied:
                return False
        with ThreadPoolExecutor(max_workers=4) as workers:
            self.assertEqual(sum(workers.map(spend, range(7))), 4)


if __name__ == "__main__":
    unittest.main()
