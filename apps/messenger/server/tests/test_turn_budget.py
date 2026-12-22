import concurrent.futures
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import tempfile
import unittest
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
from turn_budget import Budget, closed_rules, initial_rules
from turn_stage import discovery, stage, SYSTEM_NAME
import hashlib
from unittest.mock import patch


class TurnBudgetTest(unittest.TestCase):
    def setUp(self):
        self.files = tempfile.TemporaryDirectory()
        self.addCleanup(self.files.cleanup)
        self.root = Path(self.files.name)
        self.now = datetime(2026, 12, 3, 12, 0, tzinfo=timezone.utc)
        self.calls = []
        self.where = self.root / "budget"
        self.new = lambda apply: Budget(self.where, lambda:self.now, apply)
        self.budget = self.new(self.calls.append)

    def approve(self, expires=None):
        self.budget.approve("2026-12", 2000, 7000, 3000, expires or self.now + timedelta(days=2))

    def test_closed_by_default_and_persistent_no_refill(self):
        with self.assertRaises(ValueError): self.budget.grant(1000, 30)
        self.approve()
        self.assertFalse(self.calls)
        with self.assertRaises(ValueError): self.approve()
        self.assertEqual(self.budget.grant(500,60),1500)
        self.assertIn("quota until 500 bytes", self.calls[-1])
        self.assertTrue(self.calls[-1].startswith(closed_rules()))
        self.assertEqual(self.new(self.calls.append).grant(1500,60),0)
        with self.assertRaises(ValueError): self.budget.grant(1,1)

    def test_approval_is_restricted_to_verified_remainder_and_current_month(self):
        for month, free, reserve in [("2027-01",8000,3000),("2026-12",6999,3000),("2026-12",7000,-1)]:
            with self.assertRaises(ValueError):
                self.budget.approve(month,2000,free,reserve,self.now+timedelta(days=1))
        with self.assertRaises(ValueError): self.approve(self.now-timedelta(seconds=1))
        with self.assertRaises(ValueError): self.approve(self.now.replace(tzinfo=None))

    def test_partial_failure_reserves_all_bytes_before_any_kernel_write(self):
        self.approve()
        def interrupted(_):
            self.assertEqual(json.loads((self.where/"2026-12.json").read_text())["issued"],1800)
            raise OSError("simulated failed nft transaction")
        with self.assertRaises(OSError): self.new(interrupted).grant(1800,8)
        self.assertEqual(self.budget.grant(200,8),0)
        with self.assertRaises(ValueError): self.budget.grant(1,1)

    def test_verified_cash_free_plan_uses_the_same_non_refillable_journal(self):
        size = 1024 ** 3
        expiry = self.now + timedelta(minutes=5)
        def approve(plan="free", limit=size, verified_cents=1000, reserve=980, rate=9):
            return self.budget.approve_free_plan("2026-12", limit, plan, verified_cents, reserve, rate, expiry)
        for change in ({"plan": "paid"}, {"limit": size + 1}, {"verified_cents": 999},
                       {"reserve": -1}, {"rate": 0}, {"rate": 10}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                approve(**change)
        self.assertEqual(approve(), size)
        self.assertEqual(self.budget.grant(size, 86400), 0)
        self.assertIn("timeout 300s", self.calls[-1])
        with self.assertRaises(ValueError):
            self.approve()
        with self.assertRaises(ValueError):
            approve()
        with self.assertRaises(ValueError):
            self.budget.grant(1, 1)

    def test_parallel_grants_cannot_reissue_an_allowance(self):
        self.approve()
        def grant(_):
            try:
                self.new(self.calls.append).grant(500,10)
                return True
            except ValueError:
                return False
        with concurrent.futures.ThreadPoolExecutor(8) as pool:
            self.assertEqual(sum(pool.map(grant,range(10))),4)
        self.assertEqual(len(self.calls),4)

    def test_kernel_expiry_never_exceeds_free_plan_or_utc_month(self):
        self.approve(self.now+timedelta(seconds=12))
        self.budget.grant(500,60)
        self.assertIn("timeout 12s", self.calls[-1])
        self.now+=timedelta(seconds=13)
        with self.assertRaises(ValueError): self.budget.grant(100,10)
        self.now=datetime(2027,1,31,23,59,53,tzinfo=timezone.utc)
        with self.assertRaises(ValueError): self.budget.grant(1,1)
        self.budget.approve("2027-01",1000,4000,2000,self.now+timedelta(days=2))
        self.budget.grant(1000,200)
        self.assertIn("timeout 7s", self.calls[-1])

    def test_network_starts_closed_and_both_directions_share_one_gate(self):
        rules=initial_rules()
        self.assertEqual(rules.count("policy drop"),3)
        self.assertIn("ip saddr @enabled jump grant",rules)
        self.assertIn("ip daddr @enabled udp dport",rules)
        self.assertIn("hook prerouting priority -150",rules)
        self.assertIn("hook postrouting priority 110",rules)
        self.assertNotIn("quota until",rules)
        self.assertIn("169.254.0.0/16",rules)

    def test_temporary_discovery_requires_pinned_address_and_can_be_removed_after_expiry(self):
        self.addCleanup(os.umask, os.umask(0o077))
        src = self.root / "pinned"
        state = self.root / "stack"
        (state / "synapse").mkdir(parents=True)
        target = state / "synapse/homeserver.yaml"
        target.write_text('{"original":true}')
        address = "1.2.3.4"
        expected = "ec2-1-2-3-4.eu-north-1.compute.amazonaws.com"
        pin = hashlib.sha256(expected.encode("ascii")).hexdigest()
        with patch("turn_stage.STOCKHOLM_HOST_DIGEST", pin):
            with patch("turn_stage.time.time",return_value=1798000000):
                with self.assertRaises(ValueError): stage(src, "8.8.8.8", stockholm=True)
                with self.assertRaises(ValueError): stage(src, address, "/cert", "/key", stockholm=True)
                stage(src, address, stockholm=True)
                limits = dict(line.split("=", 1) for line in (src/"turn.conf").read_text().splitlines() if "=" in line)
                self.assertEqual([int(limits[k]) for k in ("max-bps","bps-capacity","total-quota","user-quota")],
                                 [96000,1000000,8,4])
                self.assertLessEqual(int(limits["max-bps"])*int(limits["total-quota"]), int(limits["bps-capacity"]))
                with self.assertRaises(ValueError): discovery(src, state, True)
                discovery(src, state, True, stockholm_ip=address)
                info = json.loads(target.read_text())
                self.assertEqual(info["turn_uris"], ["turn:"+expected+":3478?transport="+t for t in ("udp","tcp")])
                self.assertFalse(info["turn_allow_guests"])
            with patch("turn_stage.time.time",return_value=1798761600):
                with self.assertRaises(ValueError): discovery(src, state, True, stockholm_ip=address)
                discovery(src, state, False, stockholm_ip=address)
                self.assertEqual(json.loads(target.read_text()), {"original":True})

    def test_stage_and_discovery_preserve_other_homeserver_settings(self):
        src=self.root/"stage"
        old=os.umask(0o077)
        self.addCleanup(os.umask,old)
        stage(src,"1.2.3.4")
        config=(src/"turn.conf").read_text()
        self.assertIn("relay-ip=1.2.3.4",config)
        self.assertNotIn("external-ip=",config)
        for choice in ("total-quota=8","no-tcp-relay","log-file=/dev/null","no-stdout-log","denied-peer-ip=169.254.0.0"):
            self.assertIn(choice,config)
        unit=(src/SYSTEM_NAME).read_text()
        self.assertIn("NetworkNamespacePath=/run/netns/vx-turn",unit)
        self.assertNotIn((src/"turn-secret").read_text().strip(),unit)
        state=self.root/"stack"; (state/"synapse").mkdir(parents=True)
        f=state/"synapse/homeserver.yaml"; f.write_text('{"original":true}')
        reloads = []
        def fail_first_restart():
            reloads.append(None)
            if len(reloads) == 1:
                raise OSError("simulated service restart failure")
        with self.assertRaises(OSError):
            discovery(src, state, True, fail_first_restart)
        self.assertEqual(len(reloads), 2)
        self.assertEqual(json.loads(f.read_text()), {"original": True})
        self.assertFalse((state / "synapse/vellivex-turn-secret").exists())
        discovery(src,state,True); discovery(src,state,True)
        settings=json.loads(f.read_text())
        self.assertTrue(settings["original"]); self.assertFalse(settings["turn_allow_guests"])
        self.assertEqual(settings["turn_user_lifetime"],"1h")
        discovery(src,state,False)
        self.assertEqual(json.loads(f.read_text()),{"original":True})
        self.assertFalse((state/"synapse/vellivex-turn-secret").exists())
        f.write_text('{"turn_uris":["own"]}')
        with self.assertRaises(ValueError): discovery(src,state,True)


if __name__=="__main__":
    unittest.main()
