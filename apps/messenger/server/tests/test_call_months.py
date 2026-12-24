# SPDX-License-Identifier: GPL-3.0-or-later
"""No live namespaces, cloud APIs, credentials, control sockets or service changes."""
import concurrent.futures
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import call_months as calls
import conference_gate
import conference_network
import stage_conference
import turn_budget
import turn_stage


def epoch(when):
    return int(dt.datetime.fromisoformat(when).replace(tzinfo=dt.timezone.utc).timestamp())


class CalendarTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.relay = Path(temp.name) / "relay"
        self.sfu = Path(temp.name) / "conference"
        for directory in (self.relay, self.sfu):
            directory.mkdir(mode=0o700)
        self.start = epoch("2026-12-24")
        self.set_time("2026-12-24")
        self.applied = []
        self.inspections = []
        self.config = dict(public="11.22.33.44", first="2027-02", last="2027-04",
                           relay_bytes=1024**3, conference_bytes=384 * 1024**2,
                           verified_account_plan="free", available_credit_cents=1080,
                           other_use_reserve_cents=1000, maximum_usd_cents_per_gb=9,
                           free_plan_until=dt.datetime(2027, 5, 17, tzinfo=dt.timezone.utc))
        pin = hashlib.sha256(b"ec2-11-22-33-44.eu-north-1.compute.amazonaws.com").hexdigest()
        mocked = patch.object(turn_stage, "STOCKHOLM_HOST_DIGEST", pin)
        mocked.start()
        self.addCleanup(mocked.stop)
        self.budget = self.fresh()

    def set_time(self, when, boot="a"):
        seconds = epoch(when)
        self.stamp = dict(utc=seconds, boot=boot * 36, elapsed=seconds - self.start + 86400)

    def fresh(self, **overrides):
        params = dict(sample=lambda: self.stamp.copy(), inspect=self.inspections.append,
                      install=lambda target, script, check: self.applied.append((target, script, check)))
        return calls.Calendar(self.relay, self.sfu, **{**params, **overrides})

    def approve(self, **change):
        return self.budget.approve(**{**self.config, **change})

    def record(self, month="2027-02"):
        records = [json.loads(p.read_text()) for p in self.budget.journals(month)]
        self.assertEqual(*records)
        return records[0]

    def test_closed_by_default_old_trials_never_rewritten_no_early_or_late_activation(self):
        for target in calls.CAPS:
            with self.assertRaises(FileNotFoundError):
                self.budget.issue(target)
        old = [self.relay / "2027-01.json", self.sfu / "stockholm-2027-01.used",
               self.sfu / "stockholm-2026-12.used"]
        for path in old:
            path.write_bytes(b"existing approval")
        self.assertEqual(self.approve(), 80)
        self.assertEqual(self.record()["issued"], {})
        for date in ("2026-12-25", "2027-01-31T23:59:59", "2027-04-30T23:50:00", "2027-05-01"):
            self.set_time(date)
            for target in calls.CAPS:
                self.assertFalse(self.budget.issue(target))
        self.assertTrue(all(p.read_bytes() == b"existing approval" for p in old))
        self.assertFalse(self.inspections)
        self.assertFalse(self.applied)

    def test_month_requires_pinned_host_positive_window_and_whole_combined_reserve(self):
        for change in (dict(public="1.1.1.1"), dict(first="2027-01"), dict(first="2027-04", last="2027-03"),
                       dict(last="2027-05"), dict(first="2027-2"), dict(verified_account_plan="paid"),
                       dict(available_credit_cents=1079), dict(maximum_usd_cents_per_gb=0),
                       dict(other_use_reserve_cents=0), dict(conference_bytes=True), dict(relay_bytes=0),
                       dict(conference_bytes=384 * 1024**2 + 1), dict(relay_bytes=1024**3 + 1),
                       dict(free_plan_until=dt.datetime(2027, 5, 1)),
                       dict(free_plan_until=dt.datetime(2026, 12, 24, tzinfo=dt.timezone.utc))):
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.approve(**change)
        self.assertFalse((self.relay / calls.PLAN).exists())
        self.assertFalse(self.applied)

    def test_utc_month_stops_and_both_kernel_limits_are_independent(self):
        self.approve(relay_bytes=56789, conference_bytes=12345)
        self.set_time("2027-02-01T00:00:00")
        self.assertTrue(self.budget.issue("relay"))
        self.assertTrue(self.budget.issue("conference"))
        self.assertEqual([c for _, _, c in self.applied], [True, False, True, False])
        relay, conference = self.applied[1][1], self.applied[3][1]
        self.assertTrue(relay.startswith(turn_budget.closed_rules()))
        self.assertTrue(conference.startswith(conference_gate.close_rules()))
        self.assertNotIn("vx_sfu", relay)
        self.assertNotIn("vx_budget", conference)
        for script, amount, addresses in ((relay, 56789, [turn_budget.ADDRESS]),
                                          (conference, 12345, [conference_gate.LOCAL, "127.0.0.1"])):
            self.assertEqual(script.count("quota until"), 1)
            self.assertIn(f"quota until {amount} bytes counter accept", script)
            self.assertIn('meta time >= "2027-02-01 00:00:00" meta time < "2027-02-28 23:50:00"', script)
            self.assertIn("grant drop", script)
            for address in addresses:
                self.assertIn(f"{address} timeout {28 * 86400 - calls.MARGIN}s", script)
        self.set_time("2027-03-31T23:49:53")
        self.assertTrue(self.fresh().issue("relay"))
        self.assertIn("timeout 7s", self.applied[-1][1])
        self.assertIn('meta time < "2027-03-31 23:50:00"', self.applied[-1][1])
        self.assertEqual(calls.months("2028-02", "2028-02")[1], epoch("2028-03-01"))

    def test_no_reset_or_double_approval_from_either_tool(self):
        self.approve()
        self.set_time("2027-02-02")
        old = turn_budget.Budget(self.relay, lambda: dt.datetime(2027, 2, 2, tzinfo=dt.timezone.utc), self.fail)
        with self.assertRaises(ValueError):
            self.approve()
        with self.assertRaises(ValueError):
            old.approve("2027-02", 1000, 9000, 2000, self.config["free_plan_until"])
        with self.assertRaises(ValueError):
            old.grant(1, 1)
        self.assertTrue(self.budget.issue("relay"))
        self.set_time("2027-02-03", boot="b")
        self.assertFalse(self.fresh().issue("relay"))
        self.assertTrue(self.fresh().issue("conference"))
        self.assertEqual(len(self.applied), 4)

    def test_existing_future_record_blocks_entire_approval_before_any_write(self):
        (self.sfu / "stockholm-2027-04.used").write_text("existing")
        with self.assertRaises(ValueError):
            self.approve()
        self.assertFalse((self.relay / "2027-02.json").exists())
        self.assertEqual((self.sfu / "stockholm-2027-04.used").read_text(), "existing")

    def test_concurrent_workers_install_once(self):
        self.approve()
        self.set_time("2027-02-12")
        def attempt(_):
            try:
                return self.fresh().issue("relay")
            except BlockingIOError:
                return False
        with concurrent.futures.ThreadPoolExecutor(8) as pool:
            self.assertEqual(sum(pool.map(attempt, range(24))), 1)
        self.assertEqual([checked for _, _, checked in self.applied], [True, False])

    def test_outage_before_reservation_uses_no_allowance_lost_reply_after_debit_never_refunds(self):
        self.approve()
        self.set_time("2027-02-10")
        outage = Mock(side_effect=subprocess.TimeoutExpired("nft", 5))
        for service in (self.fresh(inspect=outage), self.fresh(install=outage)):
            with self.assertRaises(subprocess.TimeoutExpired):
                service.issue("conference")
        self.assertFalse(self.record()["issued"])
        def lost_reply(target, script, *, check):
            if not check:
                self.assertIn(target, self.record()["issued"])
                raise OSError("interruption after activation")
        with self.assertRaises(OSError):
            self.fresh(install=lost_reply).issue("conference")
        self.assertFalse(self.fresh().issue("conference"))
        self.assertTrue(self.fresh().issue("relay"))

    def test_one_ledger_write_fails_closed_across_restarts(self):
        self.approve()
        self.set_time("2027-02-11")
        original = turn_budget.Budget.write
        def cut_power(budget, path, record):
            if path.parent == self.sfu:
                raise OSError("write interrupted")
            original(budget, path, record)
        with patch.object(turn_budget.Budget, "write", cut_power), self.assertRaises(OSError):
            self.budget.issue("relay")
        with self.assertRaises(ValueError):
            self.fresh().issue("relay")
        self.assertTrue(all(checked for _, _, checked in self.applied))

    def test_missing_or_replaced_state_never_creates_fresh_budget(self):
        self.approve()
        self.set_time("2027-02-10")
        first, second = self.budget.journals("2027-02")
        first.chmod(0o644)
        with self.assertRaises(ValueError):
            self.budget.issue("relay")
        first.unlink()
        with self.assertRaises(FileNotFoundError):
            self.budget.issue("relay")
        first.symlink_to(second)
        with self.assertRaises(OSError):
            self.budget.issue("relay")
        self.assertFalse(self.applied)

    def test_unsynchronised_clock_backwards_jump_and_cross_month_jump_block_grants(self):
        self.approve()
        self.set_time("2027-03-01")
        self.stamp["elapsed"] -= 120
        with self.assertRaises(ValueError):
            self.budget.issue("conference")
        self.set_time("2027-03-01")
        self.assertTrue(self.budget.issue("relay"))
        self.set_time("2027-02-24", boot="b")
        with self.assertRaises(ValueError):
            self.fresh().issue("conference")
        with patch.object(calls, "run", return_value="no\n"), self.assertRaises(ValueError):
            calls.clock()
        self.assertEqual(len(self.applied), 2)

    def test_clock_change_after_reservation_spends_without_opening(self):
        self.approve()
        self.set_time("2027-03-01")
        samples = iter([self.stamp, self.stamp, dict(self.stamp, utc=self.stamp["utc"] - 1)])
        with self.assertRaises(ValueError):
            self.fresh(sample=lambda: next(samples)).issue("relay")
        self.assertFalse(self.fresh().issue("relay"))
        self.assertTrue(all(checked for _, _, checked in self.applied))

    def test_clock_reaching_month_cutoff_during_dry_run_never_opens(self):
        self.approve()
        self.set_time("2027-02-28T23:49:59")
        first = self.stamp
        self.set_time("2027-02-28T23:50:00")
        samples = iter([first, self.stamp])
        with self.assertRaises(ValueError):
            self.fresh(sample=lambda: next(samples)).issue("conference")
        self.assertFalse(self.record()["issued"])
        self.assertTrue(all(checked for _, _, checked in self.applied))

    def test_gate_rejects_an_active_set_wrong_policy_or_missing_meter(self):
        for target, hooks, jumps in (
            ("relay", dict(input="prerouting", output="postrouting", forward="forward"), dict(input=3, output=1)),
            ("conference", dict(in_guard="input", out_guard="output", no_forward="forward"),
             dict(in_guard=1, out_guard=3))):
            enabled = dict(table=calls.GATES[target][1], type="ipv4_addr", name="enabled", flags=["timeout"])
            entries = [{"set": enabled}, {"chain": {"name": "grant"}}]
            for name, hook in hooks.items():
                entries.append({"chain": dict(name=name, hook=hook, policy="drop", type="filter")})
                for _ in range(jumps.get(name, 0)):
                    entries.append({"rule": dict(chain=name, expr=[{"match": {"right": "@enabled"}},
                                                                    {"jump": {"target": "grant"}}])})
            calls.check_gate(target, entries)
            entries.append({"rule": dict(chain=next(iter(hooks)), expr=[{"accept": None}])})
            with self.assertRaises(ValueError):
                calls.check_gate(target, entries)
            entries[-1]["rule"]["expr"].insert(0, {"match": dict(left={"meta": {"key": "iifname"}},
                                                                     op="==", right="lo")})
            calls.check_gate(target, entries)
            enabled["elem"] = ["127.0.0.1"]
            with self.assertRaises(ValueError):
                calls.check_gate(target, entries)
            del enabled["elem"]
            entries[2]["chain"]["policy"] = "accept"
            with self.assertRaises(ValueError):
                calls.check_gate(target, entries)
            entries[2]["chain"]["policy"] = "drop"
            del entries[3]
            with self.assertRaises(ValueError):
                calls.check_gate(target, entries)

    def test_host_receipts_pin_the_instance_and_conference_process_namespace(self):
        relay = dict(public=self.config["public"], private="10.0.0.8", uplink="eth0", tls=False)
        conference = dict(private="10.0.0.8", uplink="eth0", inode=42)
        with (patch.object(calls, "read", side_effect=lambda path: relay if "turn" in path.name else conference),
              patch.object(calls.Path, "stat", return_value=Mock(st_ino=42)),
              patch.object(calls, "run", side_effect=["123", '{"nftables": []}']) as run,
              patch.object(calls, "check_gate") as checked):
            calls.inspect_gate("conference")
            checked.assert_called_once_with("conference", [])
            self.assertIn("vellivex-sfu.service", run.call_args_list[0].args)
            conference["inode"] = 43
            with self.assertRaises(ValueError):
                calls.inspect_gate("conference")
            conference["inode"] = 42
            conference["uplink"] = "eth1"
            with self.assertRaises(ValueError):
                calls.inspect_gate("conference")
            relay["public"] = "1.1.1.1"
            with self.assertRaises(ValueError):
                calls.inspect_gate("relay")
            self.assertEqual(run.call_count, 2)

    def test_missed_month_is_never_backfilled_and_expired_plan_needs_a_fresh_approval(self):
        self.approve()
        self.set_time("2027-04-10")
        self.assertTrue(self.budget.issue("conference"))
        for month in ("2027-02", "2027-03"):
            self.assertFalse(self.record(month)["issued"])
        self.set_time("2027-05-01")
        self.assertFalse(self.budget.issue("relay"))
        future = dict(first="2027-05", last="2027-05", relay_bytes=1024, conference_bytes=2048)
        with self.assertRaises(ValueError):
            self.approve(**future)
        self.approve(**future, free_plan_until=dt.datetime(2027, 6, 1, tzinfo=dt.timezone.utc))
        self.assertTrue(self.budget.issue("relay"))
        self.assertIn("quota until 1024 bytes", self.applied[-1][1])
        self.assertIn("conference", self.record("2027-04")["issued"])

    def test_dry_run_is_a_separate_bounded_nft_invocation_in_utc(self):
        with patch.object(calls.subprocess, "run") as runner:
            calls.apply("conference", "sample", check=True)
            calls.apply("relay", "sample", check=False)
        dry, live = runner.call_args_list
        self.assertIn("--check", dry.args[0])
        self.assertNotIn("--check", live.args[0])
        for call, namespace in ((dry, "vx-sfu"), (live, "vx-turn")):
            self.assertEqual(list(call.args[0])[:5], ["ip", "netns", "exec", namespace, "nft"])
            self.assertEqual(call.kwargs["env"]["TZ"], "UTC")
            self.assertLessEqual(call.kwargs["timeout"], 5)
            self.assertTrue(call.kwargs["check"])

    def test_offline_candidates_remain_pinned_and_publication_requires_current_explicit_month(self):
        public = self.config["public"]
        self.addCleanup(os.umask, os.umask(0o077))
        state = self.relay.parent / "stack"
        (state / "synapse").mkdir(parents=True)
        home = state / "synapse/homeserver.yaml"
        home.write_text('{"keep": true}')
        candidate = self.relay.parent / "candidate"
        turn_stage.stage(candidate, public, monthly=True)
        self.assertIn("max-bps=96000", (candidate / "turn.conf").read_text())
        media = stage_conference.media_candidate(public, conference_gate.LOCAL, monthly=True)
        self.assertEqual(media["rtc"]["stun_servers"], ["ec2-11-22-33-44.eu-north-1.compute.amazonaws.com:3478"])
        with self.assertRaises(ValueError):
            stage_conference.media_candidate("1.1.1.1", conference_gate.LOCAL, monthly=True)
        for day, month in (("2027-01-22", "2027-01"), ("2027-02-15", "2027-03"), ("2027-02-15", None)):
            with patch.object(turn_stage.time, "time", return_value=epoch(day)), self.assertRaises(ValueError):
                turn_stage.discovery(candidate, state, True, stockholm_ip=public, approved_month=month)
        with patch.object(turn_stage.time, "time", return_value=epoch("2027-02-02")):
            turn_stage.discovery(candidate, state, True, stockholm_ip=public, approved_month="2027-02")
            self.assertFalse(json.loads(home.read_text())["turn_allow_guests"])
            turn_stage.discovery(candidate, state, False, stockholm_ip=public)
            self.assertEqual(json.loads(home.read_text()), {"keep": True})
        self.assertFalse(self.applied)

    def test_default_network_stage_still_expires_and_monthly_setup_requires_approval(self):
        with patch.object(turn_stage.time, "time", return_value=epoch("2027-02-03")):
            with self.assertRaises(ValueError):
                conference_network.up("eth0", "10.1.2.3", self.config["public"])
        self.approve()
        with patch.object(calls, "Calendar", return_value=self.budget), self.assertRaises(ValueError):
            conference_network.up("eth0", "10.1.2.3", self.config["public"], monthly=True)


if __name__ == "__main__":
    unittest.main()
