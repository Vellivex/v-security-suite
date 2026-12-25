# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the pilot operator with synthetic private state, without Docker or AWS."""
import base64
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import manage
import release_contacts as op


def original_proxy():
    # Historical pilot kept its private group routes alongside device and media operations.
    raw = manage.proxy_config(op.DOMAIN, "tunnel")
    # The historical proxy predates the new header policy. Keep its exact pinned hash.
    modern = "".join(rule + "\n" for rule in manage.private_upstream_headers())
    raw = raw.replace(modern, "            header_up -Forwarded\n")
    line = next(row for row in raw.splitlines() if "@matrix path" in row)
    names = ("email/request email/verify erasure/request erasure/confirm erasure/status erasure/execute "
             "hardened/status hardened/checkout hardened/portal call/create call/send call/poll call/end "
             "hardened/web-access group-call/v1/capabilities group-call/v1/create group-call/v1/accept "
             "group-call/v1/lease group-call/v1/send group-call/v1/poll group-call/v1/end "
             "devices/request devices/confirm media/view-once")
    paths = "".join(" /_synapse/client/vellivex/" + name for name in names.split())
    return raw.replace(line, line.split(" /_synapse")[0] + paths).encode()


def legacy_manager():
    # In source archives the older revision may not be available. Keep the
    # orchestration tests executable using only the published release files.
    try:
        original = subprocess.check_output(
            ["git", "show", "455efc0:apps/messenger/server/deploy/manage.py"],
            cwd=op.STAGE, stderr=subprocess.DEVNULL)
    except (FileNotFoundError, subprocess.CalledProcessError):
        current = (op.STAGE / "deploy/manage.py").read_bytes()
        # Omit the modern supplemental helper and give the packer distinct
        # pre-update bytes in this standalone synthetic fixture.
        current = current[:current.index(b"def verified_closure_rows(")] + current[current.index(b"def restore("):]
        return current.replace(b'("erasure-closures.json", "contact-names.json")', b'("erasure-closures.json",)')
    if op.digest(original) != op.BEFORE["deploy/manage.py"]:
        raise AssertionError("The historical manager differs from the reviewed release")
    return original


class PilotFixture(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.source = self.root / "source"
        self.state = self.root / "state"
        self.data = self.state / "synapse"
        (self.source / "deploy").mkdir(parents=True)
        for name in op.COMPOSE:
            shutil.copy(op.STAGE / "deploy" / name, self.source / "deploy" / name)
        # The historical contact installer only supports its original broker. Pin its
        # test inputs to that revision where possible. Standalone source archives use
        # the same isolated simulation as the legacy manager fixture below. Never
        # change the operator's real acceptance list to include the new release.
        legacy_stage = self.root / "legacy-stage"
        legacy_stage.mkdir()
        for name in ("vellivex_email_state.py", "vellivex_email_auth.py", "deploy/manage.py",
                     "vellivex_contacts.py", "vellivex_contact_state.py"):
            try:
                staged = subprocess.check_output(
                    ["git", "show", "33f214cef0806753c066db4d24b2da1ce9a0c7e6:apps/messenger/server/" + name],
                    cwd=op.STAGE, stderr=subprocess.DEVNULL)
            except (FileNotFoundError, subprocess.CalledProcessError):
                staged = (op.STAGE / name).read_bytes()
            destination = legacy_stage / name
            destination.parent.mkdir(exist_ok=True)
            destination.write_bytes(staged)
        self.enterContext(patch.object(op, "STAGE", legacy_stage))
        for name in ("vellivex_email_state.py", "vellivex_email_auth.py"):
            original = (op.STAGE / name).read_bytes()
            synthetic_archive = op.digest(original) != op.AFTER[name]
            if synthetic_archive:
                self.enterContext(patch.dict(op.AFTER, {name: op.digest(original)}))
            if name.endswith("state.py"):
                original = original.replace(b"\nfrom vellivex_contact_state import ContactBook\n", b"")
                original = original.replace(b"        self.contacts = ContactBook(self)\n", b"")
                original = original.replace(b"            self.contacts.install(db)\n", b"")
            else:
                original = original.replace(b"        from vellivex_contacts import ContactDirectory\n", b"")
                original = original.replace(b"        self.contacts = ContactDirectory(self)\n", b"")
            if synthetic_archive:
                self.enterContext(patch.dict(op.BEFORE, {name: op.digest(original)}))
            else:
                self.assertEqual(op.digest(original), op.BEFORE[name])
            (self.source / name).write_bytes(original)
        for name in op.UNCHANGED:
            shutil.copy(Path(__file__).resolve().parents[1] / name, self.source / name)
        self.enterContext(patch.dict(op.UNCHANGED, {"vellivex_erasure.py": op.file_hash(self.source / "vellivex_erasure.py")}))
        manager = legacy_manager()
        if op.digest(manager) != op.BEFORE["deploy/manage.py"]:
            self.enterContext(patch.dict(op.BEFORE, {"deploy/manage.py": op.digest(manager)}))
            current = (op.STAGE / "deploy/manage.py").read_bytes()
            joined = current[:current.index(b"def verified_closure_rows(")] + current[current.index(b"def restore("):]
            self.enterContext(patch.dict(op.AFTER, {"deploy/manage.py": op.digest(joined)}))
        (self.source / "deploy/manage.py").write_bytes(manager)
        self.state.mkdir(mode=0o700)
        self.data.mkdir(mode=0o700)
        self.proxy = self.state / "Caddyfile"
        op.write_private(self.state / "deployment.lock", b"")
        op.write_private(self.proxy, original_proxy())
        self.assertEqual(op.digest(original_proxy()), op.PROXY_HASH)
        manage.write_config(self.state / "deployment.json", {
            "format": 1, "mode": "tunnel", "uid": os.getuid(), "gid": os.getgid(), "domain": op.DOMAIN,
            "project": op.project_name(self.state)})
        self.home = manage.config_for(op.DOMAIN, "fixture", "smtp.example.test", "owner@example.test",
                                      "synthetic", 465, "fixture")
        self.home["modules"].append({"module": "vellivex_group_calls.GroupCallRelay", "config": {}})
        manage.write_config(self.data / "homeserver.yaml", self.home)
        for name in ("identity-secret", "otp-secret"):
            op.write_private(self.data / name, b"11"*32)
        self.db = self.data / "email.sqlite"
        manage.email_state(self.data)
        with sqlite3.connect(self.db) as connection:
            # Recreate the exact pre-contact schema in disposable test storage.
            for trigger in ("contact_closure_insert", "contact_closure_update"):
                connection.execute("DROP TRIGGER " + trigger)
            connection.execute("DROP TABLE contact_profiles")
            connection.execute("DROP TABLE contact_claims")
            connection.execute("INSERT INTO mail_attempts VALUES (?)", (int(time.time()),))
        connection.close()
        self.runtime = Mock()
        self.runtime.start.side_effect = self.simulate_start
        self.rollout = op.Rollout(self.source, self.state, self.runtime)
        self.sha = hashlib.sha256(b"synthetic archive").hexdigest()
        now = int(time.time())
        self.receipt = self.root / "independent.json"
        self.report = {"domain": op.DOMAIN, "s3_encryption": "AES256", "created_at": now-80,
                       "verified_at": now-5, "encrypted_bytes": 9999, "age_decrypted": True, "pg_restore_17": True,
                       "sqlite_integrity": True, "s3_sha256": base64.b64encode(bytes.fromhex(self.sha)).decode()}
        manage.write_config(self.receipt, self.report)
        self.authorized = {"restart": True, "receipt": self.receipt, "verified_sha256": self.sha}

    def simulate_start(self):
        if op.file_hash(self.source / "vellivex_contacts.py") == op.AFTER["vellivex_contacts.py"]:
            manage.email_state(self.data)

    def takesnapshot(self):
        return {path.relative_to(self.root): path.read_bytes() for path in self.root.rglob("*") if path.is_file()}

    def test_dry_run_and_missing_consent_are_read_only(self):
        initial = self.takesnapshot()
        self.assertEqual(self.rollout.execute("dry-run"), "original")
        for action, flags in (("install", {}), ("dry-run", {"restart": True}),
                              ("install", {"restart": True}), ("install", {"receipt": self.receipt})):
            with self.assertRaises(op.Refused):
                self.rollout.execute(action, **flags)
        self.assertEqual(initial, self.takesnapshot())
        self.runtime.stop.assert_not_called()

    def test_missing_old_invalid_or_incomplete_backup_proof_blocks_activation(self):
        for key, value in (("verified_at", 1), ("created_at", 1), ("domain", "other.example.test"),
                           ("encrypted_bytes", True), ("s3_encryption", "other"), ("age_decrypted", False),
                           ("sqlite_integrity", False), ("pg_restore_17", "true"), ("s3_sha256", "wrong")):
            manage.write_config(self.receipt, {**self.report, key: value})
            with self.assertRaises(op.Refused):
                self.rollout.execute("install", **self.authorized)
        manage.write_config(self.receipt, self.report)
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **{**self.authorized, "verified_sha256": "01"*32})
        self.receipt.chmod(0o644)
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        self.runtime.stop.assert_not_called()

    def test_install_and_rollback_are_idempotent_with_no_database_rewind(self):
        private = {item: (self.data / item).read_bytes() for item in ("identity-secret", "otp-secret", "homeserver.yaml")}
        self.assertEqual(self.rollout.execute("install", **self.authorized), "enabled")
        self.assertEqual(self.rollout.execute("install", **self.authorized), "enabled")
        self.assertEqual(self.runtime.stop.call_count, 1)
        self.assertEqual(self.proxy.read_bytes().replace(op.SUFFIX, b""), original_proxy())
        self.assertEqual(self.proxy.read_bytes().count(op.PREFIX), 4)
        self.assertEqual(self.rollout.inventory(), "enabled")
        self.assertEqual(self.rollout.execute("dry-run"), "enabled")
        self.assertFalse(any((self.rollout.saved / p).exists() for p in [*private, "email.sqlite"]))
        state = manage.email_state(self.data)
        member = state.localpart_for("member@example.test")
        state.contacts.change(member, 0, "username", "preserved")
        self.assertEqual(self.rollout.execute("rollback", **self.authorized), "original")
        self.assertEqual(self.rollout.execute("rollback", **self.authorized), "original")
        self.assertEqual(self.runtime.stop.call_count, 2)
        self.assertEqual(self.rollout.inventory(), "original")
        self.assertEqual(self.proxy.read_bytes(), original_proxy())
        self.assertEqual(state.contacts.read(member)["username"], "preserved")
        with sqlite3.connect(self.db) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM mail_attempts").fetchone()[0], 1)
        db.close()
        for name, content in private.items():
            self.assertEqual((self.data / name).read_bytes(), content)
        self.assertEqual(self.rollout.execute("install", **self.authorized), "enabled")

    def test_failed_health_check_rolls_back_files_only(self):
        self.runtime.verify.side_effect = [None, RuntimeError("test"), None]
        with self.assertRaisesRegex(op.Refused, "Original service was restored"):
            self.rollout.execute("install", **self.authorized)
        self.assertEqual(self.rollout.inventory(), "original")
        self.assertTrue(op.check_database(self.data))
        self.assertEqual(self.runtime.start.call_count, 2)
        self.assertEqual(self.rollout.verify_snapshot(), "original")

    def test_interrupted_install_requires_explicit_recovery_and_respects_drift(self):
        self.rollout.snapshot()
        op.write_private(self.rollout.saved / "phase", b"installing")
        migrated = self.source / "vellivex_contact_state.py"
        migrated.write_bytes((op.STAGE / migrated.name).read_bytes())
        self.assertEqual(self.rollout.execute("dry-run"), "interrupted")
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        self.assertEqual(self.rollout.execute("rollback", **self.authorized), "original")
        self.assertFalse(migrated.exists())
        self.rollout.execute("install", **self.authorized)
        changed = self.source / "vellivex_email_auth.py"
        changed.write_bytes(b"local change")
        with self.assertRaises(op.Refused):
            self.rollout.execute("rollback", **self.authorized)
        self.assertEqual(changed.read_bytes(), b"local change")

    def test_foreign_source_proxy_mount_and_broker_schema_fail_closed(self):
        for path in (self.proxy, self.source / "deploy/compose.yaml", self.source / "vellivex_group_calls.py"):
            initial = path.read_bytes()
            path.write_bytes(initial + b"\n# unrelated change\n")
            with self.assertRaises(op.Refused):
                self.rollout.execute("install", **self.authorized)
            path.write_bytes(initial)
        (self.source / "vellivex_contacts.py").symlink_to(self.data / "homeserver.yaml")
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        (self.source / "vellivex_contacts.py").unlink()
        with sqlite3.connect(self.db) as connection:
            connection.execute("CREATE TABLE contact_profiles(unknown INTEGER)")
        connection.close()
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        self.runtime.stop.assert_not_called()

    def test_pending_restore_and_worker_deployment_are_rejected(self):
        manage.write_config(self.data / "homeserver.yaml", {**self.home, "worker_app": "custom"})
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        manage.write_config(self.data / "homeserver.yaml", self.home)
        with sqlite3.connect(self.db) as connection:
            connection.execute("INSERT INTO erasure_restore_queue VALUES('fixture','pending')")
        connection.close()
        with self.assertRaises(op.Refused):
            self.rollout.execute("install", **self.authorized)
        self.runtime.stop.assert_not_called()

    def test_generated_backup_is_readable_in_a_fresh_complete_release(self):
        self.rollout.execute("install", **self.authorized)
        writer = self.source / "deploy/manage.py"
        namespace = {"__file__": str(writer), "__name__": "synthetic_legacy_manager"}
        oldpath = sys.path.copy()
        try:
            exec(compile(writer.read_bytes(), "manage.py", "exec"), namespace)
        finally:
            sys.path[:] = oldpath
        stack = SimpleNamespace(state=self.state, meta={"domain": op.DOMAIN}, running=lambda service: True,
                                service_states=lambda service: set(),
                                compose=lambda *args, **kwargs: kwargs["stdout"].write(b"synthetic dump"))
        for name in ("synapse-signing.key", "macaroon-secret", "invited-emails"):
            op.write_private(self.data / name, b"fixture")
        (self.data / "media").mkdir(mode=0o700)
        state = manage.email_state(self.data)
        member = state.localpart_for("member@example.test")
        state.contacts.change(member, 0, "username", "preserved")
        token = state.contacts.change(member, 1, "link", "reset")["token"]
        archive = self.root / "fixture.age"
        with patch("subprocess.run", side_effect=lambda command, **kw: shutil.copyfile(command[-1], command[-2])):
            namespace["backup"](stack, archive, "age1synthetic")
        output = self.root / "unpacked"
        manage.unpack(archive, output)
        names = manage.contact_snapshot(output)
        self.assertNotIn(token, json.dumps(names))
        self.assertNotIn(state.contacts._token_tag(token).hex(), json.dumps(names))
        self.assertFalse((output / "synapse/email.sqlite").exists())
        fresh = self.root / "restored"
        fresh.mkdir(mode=0o700)
        for name in ("identity-secret", "otp-secret"):
            shutil.copy(self.data / name, fresh / name)
        book = manage.email_state(fresh).contacts
        book.restore_names(names, names)
        self.assertEqual(book.read(member)["username"], "preserved")
        self.assertFalse(book.read(member)["link_active"])


class ContainerChecks(unittest.TestCase):
    def test_exact_container_identity_and_bind_mounts(self):
        runtime = op.Runtime(op.SOURCE, op.STATE)
        synapse = {"image": op.IMAGES["synapse"], "user": f"{os.getuid()}:{os.getgid()}",
                   "project": runtime.project, "files": ",".join(runtime.files), "ports": {}, "service": "synapse",
                   "mounts": [{"Destination": "/module", "Source": str(op.SOURCE), "Type": "bind", "RW": False},
                              {"Destination": "/data", "Source": str(op.STATE / "synapse"), "Type": "bind", "RW": True}]}
        proxy = {**synapse, "service": "proxy", "image": op.IMAGES["proxy"],
                 "ports": {"80/tcp": [{"HostIp": "127.0.0.1", "HostPort": "8080"}]},
                 "mounts": [{"Destination": "/etc/caddy/Caddyfile", "Type": "bind",
                             "Source": str(op.STATE / "Caddyfile"), "RW": False},
                            {"Destination": "/data", "Type": "volume", "Name": runtime.project + "_caddy_data", "RW": True},
                            {"Destination": "/config", "Type": "volume", "Name": runtime.project + "_caddy_config", "RW": True}]}
        for item in (synapse, proxy):
            runtime.validate(item["service"], item)
            for field in ("image", "project", "files", "service"):
                with self.assertRaises(op.Refused):
                    runtime.validate(item["service"], {**item, field: "different"})
            bad = deepcopy(item)
            bad["mounts"][0]["RW"] = True
            with self.assertRaises(op.Refused):
                runtime.validate(item["service"], bad)
            with self.assertRaises(op.Refused):
                runtime.validate(item["service"], {**item, "ports": {"80/tcp": []}})

    def test_local_docker_only_and_proxy_recreation(self):
        runtime = op.Runtime(op.SOURCE, op.STATE)
        with patch.dict(os.environ, {"DOCKER_HOST": "tcp://elsewhere.example.test", "DOCKER_CONTEXT": "example"}), \
                patch("release_contacts.subprocess.run", return_value=SimpleNamespace(stdout=b"")) as run:
            runtime.start()
        self.assertEqual(run.call_count, 2)
        for call in run.call_args_list:
            args = call.args[0]
            self.assertEqual(args[:3], ["docker", "--host", "unix:///var/run/docker.sock"])
            self.assertNotIn("DOCKER_HOST", call.kwargs["env"])
            self.assertNotIn("DOCKER_CONTEXT", call.kwargs["env"])
            self.assertIn("--no-deps", args)
            self.assertIn("--no-build", args)
            self.assertEqual(args[args.index("--pull")+1], "never")
        self.assertEqual(run.call_args_list[0].args[0][-2:], ["--no-recreate", "synapse"])
        self.assertEqual(run.call_args_list[1].args[0][-2:], ["--force-recreate", "proxy"])
