# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify synthetic hybrid and classic server archives against the real backup and restore code."""

import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

from deploy_smoke import CREDENTIAL_FILES, DEPLOY, STABLE_FILES, atomic_write, deployment, sql


def run_backup(stack, archive, recipient, *, hybrid=False, check=True):
    command = [sys.executable, str(DEPLOY / "manage.py"), "--state-dir", str(stack.state),
               "backup", str(archive), "--recipient", recipient]
    if hybrid:
        command.append("--require-post-quantum")
    return subprocess.run(command, check=check, capture_output=True, timeout=150)


def run_case(directory, *, hybrid):
    directory.mkdir(mode=0o700)
    identity = directory / "synthetic-recovery.key"
    generator = ["age-keygen", "-o", str(identity)]
    if hybrid:
        generator.append("-pq")
    subprocess.run(generator, capture_output=True, check=True, timeout=30)
    recipient = subprocess.run(["age-keygen", "-y", str(identity)], capture_output=True, text=True,
                               check=True, timeout=30).stdout.strip()
    archive = directory / "backup.age"

    with deployment(directory, "source") as source:
        source.database()
        data = source.state / "synapse"
        atomic_write(data / "synapse-signing.key", "synthetic identity marker\n")
        atomic_write(data / "invited-emails", "invitee@example.invalid\n")
        atomic_write(data / "media" / "pilot.txt", "synthetic media marker\n")
        sql(source, "SET ROLE messenger; CREATE TABLE hybrid_backup_fixture (marker text); "
                    "INSERT INTO hybrid_backup_fixture VALUES ('synthetic row')")
        identity_files = {name: (data / name).read_bytes() for name in STABLE_FILES}
        if not hybrid:
            result = run_backup(source, archive, recipient, hybrid=True, check=False)
            assert result.returncode and b"native hybrid age recipient" in result.stderr
            assert not archive.exists()
        run_backup(source, archive, recipient, hybrid=hybrid)
        with archive.open("rb") as encrypted:
            assert encrypted.readline() == b"age-encryption.org/v1\n"
            recipients = []
            for line in encrypted:
                if line.startswith(b"--- "):
                    break
                if line.startswith(b"-> "):
                    recipients.append(line.split()[1])
        expected_stanza = b"mlkem768x25519" if hybrid else b"X25519"
        assert expected_stanza in recipients, "Unexpected recipient type in archive"
        if hybrid:
            assert b"X25519" not in recipients, "Hybrid archive has a classic recipient"

    with deployment(directory, "recovery") as target:
        old_credentials = {name: (target.state / name).read_bytes() for name in CREDENTIAL_FILES}
        subprocess.run([sys.executable, str(DEPLOY / "manage.py"), "--state-dir", str(target.state),
                        "restore", str(archive), "--identity", str(identity)], check=True, timeout=180)
        recovered = target.state / "synapse"
        assert sql(target, "SELECT marker FROM hybrid_backup_fixture") == "synthetic row"
        assert (recovered / "media" / "pilot.txt").read_text() == "synthetic media marker\n"
        assert all((recovered / key).read_bytes() == value for key, value in identity_files.items())
        assert all((target.state / key).read_bytes() == value for key, value in old_credentials.items())
        assert not (target.state / "restore-in-progress").exists()
        print(f"PASS {expected_stanza.decode()}: SQL row, media, identity files and recovery credentials")


def main():
    os.umask(0o077)
    with TemporaryDirectory(prefix="vellivex-backup-") as tmp:
        root = Path(tmp)
        run_case(root / "hybrid", hybrid=True)
        run_case(root / "classic", hybrid=False)


if __name__ == "__main__":
    main()
