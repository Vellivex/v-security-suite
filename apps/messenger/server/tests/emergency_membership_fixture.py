"""Create a synthetic complimentary membership in an explicitly local dev_server fixture."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import sqlite3
import sys

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from vellivex_email_state import EmailState
from vellivex_hardened_pilot import GrandfatheredAccounts, ISSUER, pin, signing_key


ANDROID_ISSUER = "messenger-hardened-issuer.spki.b64"


def prepare(directory):
    directory.mkdir(mode=0o700)
    public = directory / "public"
    public.mkdir()
    key = ec.generate_private_key(ec.SECP256R1())
    fd = os.open(directory / ISSUER, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as out:
        out.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                    serialization.NoEncryption()))
    (public / ANDROID_ISSUER).write_text(pin(key) + "\n", encoding="ascii")


def grant(state, email, fixture):
    expected_pin = (fixture / "public" / ANDROID_ISSUER).read_text(encoding="ascii").strip()
    if pin(signing_key(fixture)) != expected_pin:
        raise ValueError("The fixture signing key does not match the Android test issuer.")
    config = json.loads((state / "homeserver.yaml").read_text())
    assert config["server_name"] == "vellivex-dev.local" and email.endswith("@example.test")
    assert config["listeners"][0]["bind_addresses"] == ["127.0.0.1"]
    module = config["modules"][0]["config"]
    assert module["mode"] == "dev" and Path(module["database"]) == state / "email.sqlite"
    auth = EmailState(state / "email.sqlite", bytes.fromhex((state / "otp-secret").read_text().strip()),
                      bytes.fromhex((state / "identity-secret").read_text().strip()))
    user = f"@{auth.localpart_for(email)}:vellivex-dev.local"
    with sqlite3.connect((state / "homeserver.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        row = db.execute("SELECT name,creation_ts FROM users WHERE name=? AND deactivated=0 AND admin=0", (user,)).fetchone()
    assert row is not None
    cohort = GrandfatheredAccounts(state, auth.identity_secret)
    with cohort.locked():
        # Never replace an existing membership or issuer.
        if cohort.exists():
            with cohort.connect("ro") as db:
                assert db.execute("SELECT count(*) FROM members").fetchone() == (0,)
        if not (state / ISSUER).exists():
            shutil.copy2(fixture / ISSUER, state / ISSUER)
        key = signing_key(state)
        if pin(key) != expected_pin:
            raise ValueError("The fixture server uses a different Hardened issuer from the Android test app.")
        cohort.initialize([row], secrets.token_hex(32), 1, key)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("fixture", type=Path)
    parser.add_argument("--state", type=Path)
    parser.add_argument("--email")
    args = parser.parse_args()
    if args.state is None:
        prepare(args.fixture.resolve())
    else:
        grant(args.state.resolve(), args.email, args.fixture.resolve())
