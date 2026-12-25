# SPDX-License-Identifier: GPL-3.0-or-later
import argparse
import io
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))

from manage import (
    FORMAT, OWNER_EMAIL, STABLE_FILES, Stack, backup, email_state, fsync_path, initialize, pack,
    private_read, proxy_config, restore, unpack, verified_closure_rows,
)


class DeploymentTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def initialize_state(self, delivery=None):
        password = self.root / "smtp"
        password.write_text("synthetic-deploy-token\n")
        password.chmod(0o600)
        state = self.root / "state"
        options = argparse.Namespace(
            domain="chat.example.test", mode="tunnel", smtp_host="smtp.example.test",
            smtp_port=465, smtp_sender=OWNER_EMAIL, smtp_username="synthetic", smtp_password_file=password,
            delivery_socket=delivery,
        )
        initialize(state, options)
        return state, options

    def test_initialization_stays_private_and_invites_the_owner_only(self):
        state, options = self.initialize_state()
        self.assertNotIn("delivery_socket", Stack(state).meta)
        self.assertFalse((state / "delivery-run").exists())
        self.assertFalse((state / "delivery-routes.yaml").exists())
        self.assertEqual(stat.S_IMODE(state.stat().st_mode), 0o700)
        private_names = ("smtp-password", "identity-secret", "otp-secret", "invited-emails", "homeserver.yaml")
        for name in private_names:
            self.assertEqual(stat.S_IMODE((state / "synapse" / name).stat().st_mode), 0o600)
        config = json.loads(private_read(state / "synapse" / "homeserver.yaml"))
        self.assertEqual(config["server_name"], "chat.example.test")
        self.assertEqual(config["database"]["name"], "psycopg2")
        self.assertFalse(config["enable_registration"])
        self.assertEqual(config["federation_domain_whitelist"], [])
        self.assertEqual(config["listeners"][0]["resources"][0]["names"], ["client"])
        self.assertEqual(private_read(state / "synapse" / "invited-emails"), OWNER_EMAIL)
        self.assertNotIn("synthetic-deploy-token", json.dumps(config))
        self.assertEqual(config["modules"][0]["config"]["smtp_password_file"], "/data/smtp-password")
        self.assertEqual(config["modules"][0]["config"]["signup_mode"], "invite")
        self.assertNotEqual(private_read(state / "synapse" / "identity-secret"),
                            private_read(state / "synapse" / "otp-secret"))
        unit = Stack(state).unit()
        self.assertIn("Requires=docker.service", unit)
        self.assertIn(" start\n", unit)
        self.assertNotIn("synthetic-deploy-token", unit)
        with self.assertRaisesRegex(ValueError, "empty state"):
            initialize(state, options)

    def test_new_stack_minimises_activity_and_profile_data_without_changing_abuse_controls(self):
        import dev_server
        state, _ = self.initialize_state()
        production = json.loads(private_read(state / "synapse" / "homeserver.yaml"))
        simulation = self.root / "loopback"
        simulation.mkdir(mode=0o700)
        previous = os.umask(0o077)
        try:
            development = json.loads(dev_server.configure(simulation, 8009).read_text())
        finally:
            os.umask(previous)
        for cfg in (production, development):
            self.assertIs(cfg["presence"]["enabled"], False)
            self.assertEqual(cfg["user_ips_max_age"], "1d")
            self.assertIs(cfg["require_auth_for_profile_requests"], True)
            self.assertIs(cfg["allow_profile_lookup_over_federation"], False)
            self.assertIs(cfg["include_profile_data_on_invite"], False)
        self.assertIs(production["listeners"][0]["x_forwarded"], True)
        self.assertIs(development["listeners"][0]["x_forwarded"], False)
        self.assertEqual(private_read(state / "Caddyfile"), proxy_config("chat.example.test", "tunnel").strip())
        for mode in ("direct", "tunnel"):
            proxy = proxy_config("chat.example.test", mode)
            for rule in ("-Referer", "-Sec-CH-*", "User-Agent Vellivex-Messenger"):
                self.assertEqual(proxy.count("header_up " + rule + "\n"), 1)
            self.assertNotIn("-Authorization", proxy)
            self.assertEqual(proxy.count("header_up X-Forwarded-For "), 1)

    def test_minimise_tracing_headers_on_each_upstream_and_preserve_auth_and_limits(self):
        for mode in ("direct", "tunnel"):
            for delivery in (None, "sealed", "sealed-and-log"):
                cfg = proxy_config("chat.example.test", mode, delivery=delivery)
                upstreams = cfg.split("        reverse_proxy ")[1:]
                self.assertEqual(len(upstreams), 3 if delivery else 1)
                for upstream in upstreams:
                    rules = upstream.split("        }", 1)[0]
                    for header in ("Referer", "Sec-CH-*", "Accept-Language", "X-Device-ID",
                                   "X-Advertising-ID", "Traceparent", "Tracestate", "Baggage",
                                   "Sentry-Trace", "X-Amzn-Trace-Id", "B3", "X-B3-*", "X-Request-ID",
                                   "X-Correlation-ID", "CF-Ray", "CDN-Loop", "Via"):
                        self.assertEqual(rules.count("header_up -" + header + "\n"), 1)
                    for header in ("Authorization", "Cookie", "Proxy-Authorization", "Origin", "Content-Type"):
                        self.assertNotIn("header_up -" + header, rules)
                    if upstream.startswith("synapse:"):
                        self.assertIn("header_up X-Forwarded-For ", rules)
                        self.assertNotIn("header_up -X-Forwarded-For", rules)
                    else:
                        for header in ("X-Forwarded-For", "X-Real-IP", "CF-Connecting-IP",
                                       "True-Client-IP", "CF-IPCountry"):
                            self.assertIn("header_up -" + header + "\n", rules)

    def test_optional_sidecar_paths_match_the_real_api_and_keep_contact_routes(self):
        from vellivex_sealed import Application, SEALED, TRANSPARENCY
        for mode in ("tunnel", "direct"):
            plain = proxy_config("chat.example.test", mode)
            for path in (SEALED, TRANSPARENCY, "sidecar.sock"):
                self.assertNotIn(path, plain)
            for selected in ("sealed", "sealed-and-log"):
                cfg = proxy_config("chat.example.test", mode, delivery=selected)
                self.assertEqual(cfg[cfg.index("    @matrix path"):], plain[plain.index("    @matrix path"):])
                self.assertIn("/_synapse/client/vellivex/contacts/resolve ", cfg)
                self.assertNotIn("header_up -Authorization", cfg)
                self.assertEqual(cfg.count("reverse_proxy unix//run/vellivex-delivery/sidecar.sock"), 2)
                self.assertEqual(cfg.count("MissingEdge not header CF-Connecting-IP *"), 2 if mode == "tunnel" else 0)
                paths = Application(None, None, object() if selected == "sealed-and-log" else None).paths
                expected = {"Post": ("POST", set(paths)), "Health": ("GET", {SEALED + "health"})}
                for name, (method, routes) in expected.items():
                    match = cfg.split(f"@delivery{name} {{\n", 1)[1].split("    }", 1)[0].splitlines()
                    self.assertEqual(match[0].strip(), "method " + method)
                    self.assertEqual(match[1].split()[0], "path")
                    self.assertEqual(set(match[1].split()[1:]), routes)
                self.assertEqual(cfg.count("header_up -X-Forwarded-For"), 2)
                self.assertEqual(cfg.count('respond "Not found" 404'), 1)
        with self.assertRaises(ValueError):
            proxy_config("chat.example.test", "direct", delivery="http://example.test")
        with self.assertRaises(ValueError):
            proxy_config("other.example.org", "direct", delivery="sealed-and-log")

    def test_socket_override_mounts_only_a_private_run_directory_read_only(self):
        state, _ = self.initialize_state("sealed-and-log")
        stack = Stack(state)
        override = state / "delivery-routes.yaml"
        self.assertEqual(stack.cmd[-2:], ["--file", str(override)])
        self.assertEqual(stack.meta["delivery_socket"], "sealed-and-log")
        self.assertIn("transparency/v1/log", private_read(state / "Caddyfile"))
        self.assertEqual(json.loads(private_read(override)), {"services": {"proxy": {"volumes": [{
            "type": "bind", "source": "${MESSENGER_STATE:?Run manage.py init}/delivery-run",
            "target": "/run/vellivex-delivery", "read_only": True, "bind": {"create_host_path": False},
        }]}}})
        run = state / "delivery-run"
        self.assertEqual(run.stat().st_mode & 0o777, 0o700)
        self.assertFalse(list(run.iterdir()))
        for name in ("sidecar.sock", "unexpected"):
            fake = run / name
            fake.write_text("synthetic")
            with self.assertRaisesRegex(ValueError, "owner-private"):
                Stack(state)
            fake.unlink()
        (run / "sidecar.sock").symlink_to(state / "Caddyfile")
        with self.assertRaisesRegex(ValueError, "owner-private"):
            Stack(state)
        (run / "sidecar.sock").unlink()
        override.write_text("{}")
        with self.assertRaisesRegex(ValueError, "mount configuration"):
            Stack(state)

    def test_signup_mode_changes_only_email_settings_and_preserves_existing_state(self):
        state, _ = self.initialize_state()
        config_path = state / "synapse" / "homeserver.yaml"
        before = json.loads(private_read(config_path))
        roster = private_read(state / "synapse" / "invited-emails")
        stack = Stack(state)
        with patch.object(stack, "service_states", return_value={"running"}), patch.object(stack, "reload_synapse") as reload:
            with self.assertRaisesRegex(ValueError, "day_limit"):
                stack.signup("public", day_limit=81)
            self.assertEqual(json.loads(private_read(config_path)), before)
            reload.assert_not_called()
            stack.signup("public", day_limit=80, month_limit=2400, ip_hour_limit=5)
            after = json.loads(private_read(config_path))
            expected = json.loads(json.dumps(before))
            expected["modules"][0]["config"].update(signup_mode="public", day_limit=80, month_limit=2400,
                                                     ip_hour_limit=5, email_hour_limit=2)
            self.assertEqual(after, expected)
            reload.assert_called_once()
            stack.signup("public")
            reload.assert_called_once()
            stack.signup("invite")
            restored = json.loads(private_read(config_path))
        expected["modules"][0]["config"]["signup_mode"] = "invite"
        self.assertEqual(restored, expected)
        self.assertEqual(private_read(state / "synapse" / "invited-emails"), roster)

    def test_signup_restores_configuration_if_reload_fails(self):
        state, _ = self.initialize_state()
        config_path = state / "synapse" / "homeserver.yaml"
        before = config_path.read_bytes()
        stack = Stack(state)
        with patch.object(stack, "service_states", return_value={"running"}), patch.object(
            stack, "reload_synapse", side_effect=[subprocess.CalledProcessError(1, "docker compose"), None],
        ) as reload:
            with self.assertRaises(subprocess.CalledProcessError):
                stack.signup("public")
        self.assertEqual(config_path.read_bytes(), before)
        self.assertEqual(reload.call_count, 2)

    def test_proxy_replaces_forwarded_for_and_tunnel_checks_edge_ip_header(self):
        direct = proxy_config("chat.example.test", "direct")
        tunnel = proxy_config("chat.example.test", "tunnel")
        self.assertIn("X-Forwarded-For {http.request.remote.host}", direct)
        self.assertIn("X-Forwarded-For {http.request.header.CF-Connecting-IP}", tunnel)
        self.assertIn("not header CF-Connecting-IP *", tunnel)
        self.assertIn("http://chat.example.test", tunnel)
        self.assertIn("/_matrix/client/*", direct)
        self.assertNotIn("/_synapse/admin", direct)
        self.assertNotIn("/_matrix/federation", direct)
        for config in (direct, tunnel):
            for route in ("self", "username", "link", "resolve"):
                self.assertIn("/_synapse/client/vellivex/contacts/" + route, config)
            self.assertNotIn("/_synapse/client/vellivex/contacts/*", config)

    def test_backup_entries_exclude_otp_and_mail_credentials_and_restore_into_new_path(self):
        synapse = self.root / "synapse"
        (synapse / "media").mkdir(parents=True)
        (self.root / "metadata.json").write_text('{"format":1,"domain":"chat.example.test"}')
        (self.root / "messenger.dump").write_bytes(b"synthetic-db")
        for name in STABLE_FILES + ("smtp-password", "otp-secret", "email.sqlite"):
            (synapse / name).write_text(name)
        (synapse / "media" / "file").write_text("synthetic ciphertext")
        archive = self.root / "backup.tar"
        pack(self.root, archive)
        restored = self.root / "restored"
        unpack(archive, restored)
        for name in STABLE_FILES:
            self.assertEqual((restored / "synapse" / name).read_text(), name)
        self.assertEqual((restored / "synapse" / "media" / "file").read_text(), "synthetic ciphertext")
        for name in ("smtp-password", "otp-secret", "email.sqlite"):
            self.assertFalse((restored / "synapse" / name).exists())

    def test_closed_receipts_restore_without_old_armed_credentials_or_otp_state(self):
        source_state, options = self.initialize_state()
        # Exercise backup and restore together, substituting local file copies for
        # external age and PostgreSQL, which have their own Docker smoke test.
        source = Stack(source_state)
        state = email_state(source_state / "synapse")
        completed = state.localpart_for("closed@example.test")
        pending = state.localpart_for("pending@example.test")
        rows = [[completed, "00"*32, "complete"], [pending, "01"*32, "pending"]]
        state.import_closures(rows)
        code = state.issue("armed@example.test", "192.0.2.1", "enroll", "test-device")
        state.set_delivery(code.id, True)
        credential = "A"*43
        self.assertEqual(state.confirm_erasure(state.localpart_for("armed@example.test"), "test-device",
                                               "enroll", code.id, code.code, credential), "armed")
        contact = state.localpart_for("contact@example.test")
        state.contacts.change(contact, 0, "username", "original")
        token = state.contacts.change(contact, 1, "link", "reset")["token"]
        later = state.localpart_for("closed-later@example.test")
        state.contacts.change(later, 0, "username", "retired")
        archive = self.root / "test.age"
        def age(args, check):
            shutil.copyfile(args[-1], args[args.index("-o")+1])
        def dump(*args, **kwargs):
            kwargs["stdout"].write(b"synthetic-pg")
        source_data = source_state / "synapse"
        import sqlite3
        for name in ("hardened.sqlite", "media-budget.sqlite", "hardened-grandfather.sqlite"):
            with sqlite3.connect(source_data / name) as fixture:
                fixture.execute("CREATE TABLE evidence(sample INTEGER)")
                fixture.execute("INSERT INTO evidence VALUES (47)")
        (source_data / "synapse-signing.key").write_text("synthetic signing identity")
        (source_data / "synapse-signing.key").chmod(0o600)
        with patch.object(source, "running", return_value=True), patch.object(source, "service_states", return_value=set()), \
                patch.object(source, "compose", side_effect=dump), patch("manage.subprocess.run", side_effect=age):
            backup(source, archive, "age1synthetic")
            state.contacts.change(contact, 2, "username", "latest")
            later_receipt = [later, "02"*32, "complete", "", "uploads-v1"]
            state.import_closures([later_receipt])
            newer_backup = self.root / "later.age"
            backup(source, newer_backup, "age1synthetic")
        dest = self.root / "destination"
        initialize(dest, options)
        target = Stack(dest)
        def load(*args, **kwargs):
            if "pg_restore" in args:
                self.assertEqual(kwargs["stdin"].read(), b"synthetic-pg")
            return SimpleNamespace(stdout=b"0")
        with patch.object(target, "database"), patch.object(target, "service_states", return_value=set()), \
                patch.object(target, "compose", side_effect=load), patch("manage.subprocess.run", side_effect=age):
            restore(target, archive, self.root / "unused-identity", closures_from=newer_backup)
        for name in ("hardened.sqlite", "media-budget.sqlite", "hardened-grandfather.sqlite"):
            snapshot = dest / "synapse" / name
            with sqlite3.connect(snapshot) as fixture:
                self.assertEqual(fixture.execute("SELECT sample FROM evidence").fetchone(), (47,))
            self.assertEqual(snapshot.stat().st_mode & 0o777, 0o600)
        self.assertTrue((dest / "synapse" / "hardened-restore-review").is_file())
        recovered = email_state(dest / "synapse")
        self.assertEqual(sorted(recovered.export_closures()), sorted([*rows, later_receipt]))
        self.assertIsNone(recovered.lookup_credential(credential))
        self.assertIsNone(recovered.contacts.resolve(contact, "username", "original"))
        self.assertIsNone(recovered.contacts.resolve(contact, "username", "retired"))
        self.assertEqual(recovered.contacts.resolve(contact, "username", "latest"), contact)
        self.assertIsNone(recovered.contacts.resolve(contact, "token", token))
        self.assertFalse(recovered.contacts.read(contact)["link_active"])
        self.assertIsNone(recovered.consume(code.id, code.code))
        self.assertEqual(recovered.erasure_status(completed), "pending")
        self.assertEqual(set(recovered.restored_closures()), {completed, pending, later})
        with patch.object(target, "database"), patch.object(target, "service_states", return_value=set()), \
                patch.object(target, "compose") as launch:
            with self.assertRaisesRegex(ValueError, "closures are still pending"):
                target.start()
            self.assertEqual(launch.call_count, 1)
            self.assertIn("vellivex_restore", launch.call_args.args)
            for subject in recovered.restored_closures():
                recovered.finish_restored_closure(subject)
            self.assertEqual(recovered.erasure_status(completed), "complete")
            self.assertEqual(recovered.pending_erasures(), [pending])
            target.start()
            self.assertEqual(launch.call_args.args, ("up", "-d", "--wait"))

    def test_supplemental_closures_must_match_the_server_identity_and_known_receipts(self):
        (self.root / "synapse").mkdir()
        (self.root / "synapse" / "identity-secret").write_bytes(b"fixture identity")
        (self.root / "metadata.json").write_text(json.dumps({"format": FORMAT, "domain": "example.test", "erasure_closures": 1}))
        receipt = ["vx_" + "a"*32, "ab"*32, "complete"]
        ledger = self.root / "erasure-closures.json"
        ledger.write_text(json.dumps([receipt]))
        with self.assertRaisesRegex(ValueError, "deployment"):
            verified_closure_rows(self.root, "example.test", [], b"different identity")
        for rows in ([], [[receipt[0], "cd"*32, "complete"]], [[*receipt[:2], "pending"]]):
            ledger.write_text(json.dumps(rows))
            with self.assertRaisesRegex(ValueError, "omits or conflicts"):
                verified_closure_rows(self.root, "example.test", [receipt], b"fixture identity")

    def test_restore_rejects_path_traversal_and_symlinks_before_extraction(self):
        for filename, kind in (("synapse/media/../../escape", tarfile.REGTYPE),
                               ("synapse/media/bad-link", tarfile.SYMTYPE)):
            with self.subTest(filename=filename):
                archive = self.root / "untrusted.tar"
                with tarfile.open(archive, "w") as output:
                    item = tarfile.TarInfo(filename)
                    item.type = kind
                    item.linkname = "/etc/passwd"
                    if kind == tarfile.REGTYPE:
                        item.size = 1
                    output.addfile(item, io.BytesIO(b"x") if item.size else None)
                with self.assertRaisesRegex(ValueError, "invalid path"):
                    unpack(archive, self.root / "target")
                self.assertFalse((self.root / "target").exists())

    def test_restarting_synapse_must_be_quiescent_before_dump(self):
        state, _ = self.initialize_state()
        stack = Stack(state)
        output = self.root / "backup.age"
        check_state = ("ps", "--all", "--format", "{{.State}}")

        def compose(*args, **_):
            if args == (*check_state, "database"):
                return SimpleNamespace(stdout="running\n")
            if args == (*check_state, "synapse"):
                return SimpleNamespace(stdout="restarting\n")
            self.assertIn(args, (("stop", "-t", "30", "synapse"), ("up", "-d", "--wait", "synapse")))
            return SimpleNamespace()

        with patch.object(stack, "compose", side_effect=compose) as command:
            with self.assertRaisesRegex(ValueError, "Could not confirm that Synapse stopped"):
                backup(stack, output, "age1synthetic")
        self.assertIn(call("stop", "-t", "30", "synapse"), command.call_args_list)
        self.assertIn(call("up", "-d", "--wait", "synapse"), command.call_args_list)
        self.assertFalse(output.exists())

    def test_restore_refuses_active_or_transitional_services(self):
        state, _ = self.initialize_state()
        stack = Stack(state)
        for service in ("proxy", "synapse"):
            for status in ("running", "restarting", "paused", "removing"):
                with self.subTest(service=service, status=status):
                    def compose(*args, **_):
                        self.assertEqual(args[:4], ("ps", "--all", "--format", "{{.State}}"))
                        return SimpleNamespace(stdout=f"{status}\n" if args[-1] == service else "exited\n")

                    with patch.object(stack, "compose", side_effect=compose):
                        with self.assertRaisesRegex(ValueError, "unpublished deployment"):
                            restore(stack, self.root / "unread-backup", self.root / "unused-identity")
        self.assertFalse((state / "restore-in-progress").exists())
        with patch.object(stack, "service_states", return_value=set()), patch.object(stack, "database") as database:
            with self.assertRaisesRegex(ValueError, "current trusted closure backup"):
                restore(stack, self.root / "unread-backup", self.root / "unused-identity")
            database.assert_not_called()

    def restore_fixture(self):
        state, options = self.initialize_state()
        stack = Stack(state)
        source = self.root / "source"
        synapse = source / "synapse"
        (synapse / "media").mkdir(parents=True)
        (source / "metadata.json").write_text(json.dumps({"format": FORMAT, "domain": options.domain, "erasure_closures": 1}))
        (source / "erasure-closures.json").write_text("[]")
        (source / "messenger.dump").write_bytes(b"synthetic-db")
        for name in STABLE_FILES:
            (synapse / name).write_text("restored " + name + "\n")
        (synapse / "media" / "fixture").write_text("encrypted media fixture")
        archive = self.root / "fixture.tar"
        pack(source, archive)

        def compose(*args, **kwargs):
            if args[:4] == ("ps", "--all", "--format", "{{.State}}"):
                return SimpleNamespace(stdout="")
            if "psql" in args:
                return SimpleNamespace(stdout=b"0\n")
            self.assertIn("pg_restore", args)
            self.assertTrue((state / "restore-in-progress").is_file())
            self.assertEqual(kwargs["stdin"].read(), b"synthetic-db")
            return SimpleNamespace()

        def decrypt(command, *, check):
            self.assertEqual(command[:2], ["age", "-d"])
            self.assertTrue(check)
            shutil.copyfile(archive, command[command.index("-o") + 1])

        self.enterContext(patch.object(stack, "database"))
        command = self.enterContext(patch.object(stack, "compose", side_effect=compose))
        self.enterContext(patch("manage.subprocess.run", side_effect=decrypt))
        return stack, archive, command

    def test_failed_install_and_rollback_keep_previous_identity_and_block_start(self):
        stack, archive, command = self.restore_fixture()
        data = stack.state / "synapse"
        identity = private_read(data / "identity-secret")
        rename = os.rename

        def fail_install(source, target):
            if Path(source).name in {"replacement", "synapse-before-restore"}:
                raise OSError("injected directory installation failure")
            rename(source, target)

        with patch("manage.os.rename", side_effect=fail_install):
            with self.assertRaisesRegex(OSError, "directory installation failure"):
                restore(stack, archive, self.root / "unused-identity", closures_from=archive)
        self.assertTrue(any("pg_restore" in invocation.args for invocation in command.call_args_list))
        self.assertEqual(private_read(stack.state / "synapse-before-restore/identity-secret"), identity)
        self.assertTrue((stack.state / "restore-in-progress").is_file())
        with self.assertRaisesRegex(ValueError, "interrupted restore"):
            stack.start()
        stack.database.assert_called_once()

    def test_marker_fsync_failure_prevents_postgres_import(self):
        stack, archive, command = self.restore_fixture()
        marker = stack.state / "restore-in-progress"

        def fail_marker_sync(path, flags=0):
            if path == stack.state and marker.exists():
                raise OSError("injected restore marker fsync failure")
            fsync_path(path, flags)

        with patch("manage.fsync_path", side_effect=fail_marker_sync):
            with self.assertRaisesRegex(OSError, "marker fsync failure"):
                restore(stack, archive, self.root / "unused-identity", closures_from=archive)
        self.assertFalse(any("pg_restore" in invocation.args for invocation in command.call_args_list))
        self.assertTrue((stack.state / "synapse/identity-secret").is_file())
