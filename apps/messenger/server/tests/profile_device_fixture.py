# SPDX-License-Identifier: GPL-3.0-or-later
"""A linked session on a disposable loopback Synapse, separate from Android's SDK."""
from argparse import ArgumentParser
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3

from emergency_membership_fixture import prepare, grant
from smoke import http

ORIGIN = "http://127.0.0.1:8008"
EMAIL = "rotate@example.test"
MX = "/_matrix/client/v3/"
VX = "/_synapse/client/vellivex/"


def require(condition):
    if not condition:
        raise RuntimeError("Isolated profile fixture verification failed")


def check_devices(db, user, expected):
    # Synapse reserves cross-signing key IDs as hidden rows in the same table.
    # Only permit exact public key reservations, never a residual sign-in device.
    keys = {}
    for kind, raw in db.execute("SELECT keytype,keydata FROM e2e_cross_signing_keys WHERE user_id=?", (user,)):
        value = json.loads(raw)
        require(kind in ("master", "self_signing", "user_signing") and value["user_id"] == user)
        public, = value["keys"].values()
        keys[public] = kind + " signing key"
    visible = set()
    for device, hidden, name in db.execute("SELECT device_id,hidden,display_name FROM devices WHERE user_id=?", (user,)):
        if hidden == 1:
            require(device in keys and name == keys[device])
        else:
            require(hidden == 0 and device not in keys)
            visible.add(device)
    require(len(visible) == expected)
    tokens = db.execute("SELECT device_id FROM access_tokens WHERE user_id=?", (user,)).fetchall()
    require({row[0] for row in tokens} == visible)
    if not expected:
        require(db.execute("SELECT count(*) FROM refresh_tokens WHERE user_id=?", (user,)).fetchone() == (0,))


def run(state, action):
    cfg = json.loads((state / "homeserver.yaml").read_text())
    module = cfg["modules"][0]["config"]
    require(cfg["server_name"] == "vellivex-dev.local" and cfg["public_baseurl"] == ORIGIN + "/")
    require(cfg["listeners"][0]["bind_addresses"] == ["127.0.0.1"])
    require(module["mode"] == "dev" and module["profile_replacement_test_accounts"] == [EMAIL])
    require(Path(module["database"]) == state / "email.sqlite" and not state.stat().st_mode & 0o077)
    session = state / "linked.fixture"
    if action == "seed":
        require(not session.exists())
        issuer = state / "fixture-issuer"
        prepare(issuer)
        status, challenge = http("POST", ORIGIN, VX + "email/request", {"email": EMAIL})
        require(status == 200)
        code = json.loads((state / "mail" / (challenge["challenge_id"] + ".json")).read_text())["code"]
        status, reply = http("POST", ORIGIN, VX + "email/verify",
                             {"challenge_id": challenge["challenge_id"], "code": code})
        require(status == 200)
        status, device = http("POST", ORIGIN, MX + "login", {"type": "m.login.token",
                              "token": reply["login_token"], "device_id": "LINKED"})
        require(status == 200)
        token = device["access_token"]
        grant(state, EMAIL, issuer)
        require(http("POST", ORIGIN, VX + "erasure/status", {}, token)[1]["replace_profile_v1"] is True)
        require(http("POST", ORIGIN, MX + "createRoom", {"preset": "private_chat"}, token)[0] == 200)
        with session.open("x") as output:
            json.dump([device["user_id"], token], output)
        # Model a device linked over an hour earlier. Keep every mail attempt in the global budget.
        with closing(sqlite3.connect(state / "email.sqlite")) as db, db:
            require(db.execute("UPDATE challenges SET created_at=created_at-3605").rowcount == 1)
    else:
        user, token = json.loads(session.read_text())
        require(http("GET", ORIGIN, MX + "account/whoami", bearer=token)[0] in (401, 403))
        with closing(sqlite3.connect((state / "homeserver.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
            require(db.execute("SELECT deactivated FROM users WHERE name=?", (user,)).fetchone() == (1,))
            require(db.execute("SELECT count(*) FROM access_tokens WHERE user_id=?", (user,)).fetchone() == (0,))
            check_devices(db, user, 0)
            active = db.execute("SELECT name FROM users WHERE deactivated=0 AND name LIKE '@vx_%'").fetchall()
            require(len(active) == 1 and active[0][0] != user)
            fresh = active[0][0]
            check_devices(db, fresh, 1)
            require(db.execute("SELECT count(*) FROM local_current_membership WHERE user_id=?", (fresh,)).fetchone() == (0,))
        session.unlink()
        print("Linked profile retired and replacement isolated")


if __name__ == "__main__":
    os.umask(0o077)
    parser = ArgumentParser()
    parser.add_argument("action", choices=("seed", "verify"))
    parser.add_argument("state", type=Path)
    args = parser.parse_args()
    run(args.state.resolve(strict=True), args.action)
