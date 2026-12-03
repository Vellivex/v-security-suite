# SPDX-License-Identifier: GPL-3.0-or-later
from hashlib import sha256
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import release_private_pilot as release


class PrivatePilotReleaseTests(TestCase):
    def setUp(self):
        root = Path(self.enterContext(TemporaryDirectory()))
        self.stage, self.source, self.state = [root / name for name in ("stage", "source", "state")]
        for directory in (self.stage, self.source, self.state):
            directory.mkdir()
            (directory / "deploy").mkdir()
        self.stack = SimpleNamespace(state=self.state)
        (self.state / "synapse").mkdir()
        self.pin = root / "pin"
        self.pin.write_bytes(b"fixture public key")
        self.proxy = root / "Caddyfile"
        self.proxy.write_bytes(b"existing TLS ingress")
        (self.source / release.MODULE).write_bytes(b"old broker")
        self.enterContext(patch.object(release, "BASE", self.stage))
        self.enterContext(patch.object(release.broker, "SOURCE", self.source))
        self.enterContext(patch.object(release.broker, "PROXY", self.proxy))
        old = sha256(b"old broker").hexdigest()
        self.enterContext(patch.object(release, "ORIGINAL", old))
        self.enterContext(patch.object(release, "ORIGINALS", {release.MODULE: old, release.MANAGER_FILE: sha256(b"old manager").hexdigest()}))
        (self.source / release.MANAGER_FILE).write_bytes(b"old manager")
        self.enterContext(patch.object(release, "RELEASE_PIN", sha256(self.pin.read_bytes()).hexdigest()))
        fake_files = {}
        for name in release.FILES:
            contents = ("# fixture reviewed " + name).encode()
            (self.stage / name).write_bytes(contents)
            fake_files[name] = sha256(contents).hexdigest()
        self.enterContext(patch.object(release, "FILES", fake_files))
        self.enterContext(patch.object(release, "signing_key"))
        self.enterContext(patch.object(release, "pin", return_value="fixture public key"))
        for fn in ("probe", "require_archive", "stop_broker", "start_broker", "wait_probe"):
            self.enterContext(patch.object(release.broker, fn, Mock()))

    def test_apply_and_rollback_preserve_original_bytes_and_ingress(self):
        release.apply(self.stack, "install", self.state / "a.age", self.pin)
        self.assertEqual(release.inspect(), release.FILES)
        release.apply(self.stack, "rollback")
        self.assertEqual((self.source / release.MODULE).read_bytes(), b"old broker")
        self.assertEqual((self.source / release.MANAGER_FILE).read_bytes(), b"old manager")
        self.assertFalse((self.source / "vellivex_hardened_pilot.py").exists())
        self.assertEqual(self.proxy.read_bytes(), b"existing TLS ingress")
        self.assertEqual(release.broker.stop_broker.call_count, 2)

    def test_broker_rollback_preserves_backup_support_after_first_grant(self):
        release.apply(self.stack, "install", self.state / "archive.age", self.pin)
        (self.state / "synapse/hardened-grandfather.sqlite").touch()
        release.apply(self.stack, "rollback")
        self.assertEqual(release.broker.source_hash(self.source / release.MANAGER_FILE),
                         release.FILES[release.MANAGER_FILE])
        self.assertEqual((self.source / release.MODULE).read_bytes(), b"old broker")

    def test_failed_health_check_reinstates_verified_alpha15(self):
        release.broker.wait_probe.side_effect = [RuntimeError("test health failure"), None]
        with self.assertRaisesRegex(RuntimeError, "health failure"):
            release.apply(self.stack, "install", self.state / "a.age", self.pin)
        self.assertEqual((self.source / release.MODULE).read_bytes(), b"old broker")
        self.assertEqual(self.proxy.read_bytes(), b"existing TLS ingress")

    def test_unrecognized_release_and_wrong_pin_do_not_stop_service(self):
        self.pin.write_bytes(b"other issuer")
        with self.assertRaises(ValueError):
            release.apply(self.stack, "install", self.state / "a.age", self.pin)
        (self.source / release.MODULE).write_bytes(b"unexpected")
        with self.assertRaises(ValueError):
            release.apply(self.stack, "preflight")
        release.broker.stop_broker.assert_not_called()
