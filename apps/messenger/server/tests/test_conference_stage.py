# SPDX-License-Identifier: GPL-3.0-or-later
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import conference_gate as gate
import conference_network as network
import manage
import release_contacts as contacts
import stage_conference as plan


class ConferenceStage(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.snapshot = self.root / "snapshot"
        self.snapshot.mkdir(mode=0o700)
        self.home = manage.config_for(plan.DOMAIN, "synthetic-only", "local", "a@example.test",
                                      "service", 587, "other-synthetic-value")
        self.home["modules"].append({"module": plan.GROUP, "config": {}})
        self.home["turn_uris"] = ["turn:untouched.invalid:3478"]
        self.base = manage.proxy_config(plan.DOMAIN, "tunnel").encode().replace(contacts.SUFFIX, b"")
        stub = patch.object(contacts, "PROXY_HASH", hashlib.sha256(self.base).hexdigest())
        stub.start()
        self.addCleanup(stub.stop)
        self.proxy = contacts.ingress(self.base)[1]
        manage.atomic_write(self.snapshot / "Caddyfile", self.proxy.decode())
        manage.write_config(self.snapshot / "homeserver.yaml", self.home)

    def test_private_candidates_only(self):
        destination = self.root / "out"
        with patch.object(plan, "trial_host", return_value="discovery.invalid"):
            result = plan.stage(self.snapshot, destination, "11.22.33.44", 1001)
            with self.assertRaises(ValueError):
                plan.stage(self.snapshot, destination, "11.22.33.44", 1001)
        self.assertEqual(result["combined_bytes"], 3_000_000_000)
        self.assertFalse(result["activation_enabled"])
        self.assertFalse(result["media_estimate_below_separate_budget"])
        self.assertEqual(result["seconds_at_estimated_combined_rate"], 214)
        for path in destination.iterdir():
            self.assertEqual(path.stat().st_mode & 0o077, 0)
            self.assertNotIn("synthetic", path.read_text())
        livekit = json.loads((destination / "livekit.yaml").read_text())
        self.assertEqual(livekit["bind_addresses"], ["127.0.0.1"])
        self.assertFalse(livekit["room"]["auto_create"])
        self.assertEqual(livekit["room"]["max_participants"], 20)
        self.assertEqual(livekit["rtc"]["stun_servers"], ["discovery.invalid:3478"])
        self.assertEqual(livekit["rtc"]["udp_port"], 7882)
        self.assertEqual(livekit["rtc"]["tcp_port"], 0)
        self.assertFalse(livekit["turn"]["enabled"])
        self.assertNotIn("keys", livekit)
        caddy = (destination / "Caddyfile").read_text()
        self.assertIn("unix//run/vellivex-sfu/signal.sock", caddy)
        self.assertNotIn("control.sock", caddy)
        self.assertNotIn("/twirp", caddy)
        self.assertNotIn("/rtc/*", caddy)
        self.assertIn("rewrite @ticket " + plan.BASE + "token", caddy)
        self.assertEqual((self.snapshot / "Caddyfile").read_bytes(), self.proxy)
        self.assertEqual(self.home, json.loads((self.snapshot / "homeserver.yaml").read_text()))

    def test_monthly_candidate_models_the_smaller_conference_ceiling_and_stays_offline(self):
        with patch.object(plan, "stockholm_host", return_value="discovery.invalid"):
            report = plan.stage(self.snapshot, self.root / "out", "11.22.33.44", 1001, monthly=True)
            self.assertEqual(report["separate_conference_bytes"], 384 * 1024**2)
            self.assertFalse(report["activation_enabled"])
            with self.assertRaises(ValueError):
                plan.stage(self.snapshot, self.root / "more", "11.22.33.44", 1001,
                           monthly=True, approved_bytes=384 * 1024**2 + 1)
            self.assertFalse((self.root / "more").exists())

    def test_single_volatile_transport_only(self):
        before = deepcopy(self.home)
        staged = plan.synapse_candidate(self.home)
        self.assertEqual(self.home, before)
        self.assertEqual(staged["turn_uris"], self.home["turn_uris"])
        c = staged["modules"][-1]["config"]["conference"]
        self.assertEqual(c["max_rooms"], 1)
        self.assertIs(c["volatile_membership"], True)
        self.assertEqual(c["sfu_url"], "wss://messenger.vellivex.com")
        self.assertEqual(staged["matrix_rtc"]["transports"], [{"type": "livekit", "url": c["sfu_url"]}])
        for bad in (staged, dict(before, worker_app="worker"), dict(before, enable_registration=True),
                    dict(before, federation_domain_whitelist=["remote.invalid"]), dict(before, allow_guest_access=True)):
            with self.assertRaises(ValueError):
                plan.synapse_candidate(bad)

    def test_wrong_edge_or_address_refused(self):
        for content in (self.base, self.proxy + b"unexpected"):
            with self.assertRaises((contacts.Refused, ValueError)):
                plan.proxy_candidate(content)
        for addr in ("localhost", "127.0.0.1", "224.0.0.1", "169.254.169.254", "11.22.33.44"):
            with self.assertRaises(ValueError):
                plan.media_candidate(addr, gate.LOCAL)
        with self.assertRaises(ValueError):
            plan.render(0)
        with self.assertRaises(ValueError):
            network.rules('a"bad', "10.0.0.1")

    def test_no_turn_or_repeated_grants(self):
        self.assertEqual(plan.resources(video_kbps=0, remote_videos=0)["seconds_at_estimated_combined_rate"], 429)
        self.assertEqual(plan.resources(approved_bytes=0)["seconds_at_estimated_combined_rate"], 0)
        journal = self.root / "ledger"
        calls = []
        for n in (0, True, gate.LIMIT + 1):
            with self.assertRaises(ValueError):
                gate.issue(n, journal=journal, clock=lambda:gate.START + 60, install=calls.append)
        with self.assertRaises(ValueError):
            gate.issue(1, journal=journal, clock=lambda:gate.END - 10, install=calls.append)
        self.assertFalse(journal.exists())
        gate.issue(gate.LIMIT, journal=journal, clock=lambda:gate.END - 500, install=calls.append)
        self.assertEqual(calls, [gate.grant_rules(gate.LIMIT, 470)])
        self.assertEqual(calls[0].count("quota until"), 1)
        self.assertNotIn("vx_budget", gate.initial_rules() + calls[0] + gate.close_rules())
        with self.assertRaises(FileExistsError):
            gate.issue(1, journal=journal, clock=lambda:gate.END - 400, install=calls.append)
        self.assertEqual(len(calls), 1)

    def test_interruption_forfeits_grant(self):
        journal = self.root / "ledger"
        def fail(_):
            self.assertTrue(list(journal.iterdir()))
            raise OSError("synthetic interruption")
        with self.assertRaises(OSError):
            gate.issue(100, journal=journal, clock=lambda:gate.END - 60, install=fail)
        with self.assertRaises(FileExistsError):
            gate.issue(100, journal=journal, clock=lambda:gate.END - 60, install=self.fail)


if __name__ == "__main__":
    unittest.main()
