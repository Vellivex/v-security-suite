# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise a running local Synapse and its isolated synthetic mailbox."""

import argparse
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from pathlib import Path
import json
import secrets
from tempfile import TemporaryDirectory

from emergency_membership_fixture import prepare, grant
import time


def http(method, base, route, body=None, bearer=None, timeout=5):
    headers = {"Accept": "application/json"}
    payload = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        payload = json.dumps(body).encode()
    if bearer is not None:
        headers["Authorization"] = "Bearer " + bearer
    try:
        with urlopen(Request(base + route, data=payload, headers=headers, method=method), timeout=timeout) as reply:
            return reply.status, json.load(reply)
    except HTTPError as error:
        return error.code, {}


def check_owner_erasure(origin, mailbox, secret, email, token):
    """Exercise only this run's generated example.test account on the loopback fixture."""
    assert origin.startswith("http://127.0.0.1:") and mailbox.startswith("http://127.0.0.1:")
    assert email.endswith("@example.test")
    erasure = "/_synapse/client/vellivex/erasure/"
    request = {"email": email, "action": "enroll"}
    assert http("POST", origin, erasure + "request", request)[0] in (401, 403)
    status, challenge = http("POST", origin, erasure + "request", request, token)
    if status == 429:
        # The fixture deliberately retains the normal one-minute OTP resend window.
        time.sleep(61)
        status, challenge = http("POST", origin, erasure + "request", request, token)
    assert status == 200 and set(challenge) == {"challenge_id"}, status
    status, delivery = http("GET", mailbox, "/" + challenge["challenge_id"], bearer=secret)
    assert status == 200, status
    credential = secrets.token_urlsafe(32)
    status, result = http("POST", origin, erasure + "confirm",
                          {**challenge, "action": "enroll", "code": delivery["code"], "credential": credential}, token)
    assert status == 200 and result.get("state") == "armed", status
    assert http("GET", origin, "/_matrix/client/v3/account/whoami", bearer=token)[0] == 200
    # A normal sign-out cannot substitute for closure: the one-use account credential
    # must close this account, invalidate its session, and leave a replayable receipt.
    for _ in range(30):
        status, result = http("POST", origin, erasure + "execute", {"credential": credential})
        if status == 200 and result.get("state") == "complete":
            break
        assert status == 202 and result.get("state") == "pending", status
        time.sleep(1)
    else:
        raise AssertionError("Synthetic account closure did not complete")
    assert http("POST", origin, erasure + "execute", {"credential": credential}) == (200, {"state": "complete"})
    assert http("GET", origin, "/_matrix/client/v3/account/whoami", bearer=token)[0] in (401, 403)
    status, challenge = http("POST", origin, "/_synapse/client/vellivex/email/request", {"email": email})
    assert status == 200 and set(challenge) == {"challenge_id"}, status
    assert http("GET", mailbox, "/" + challenge["challenge_id"], bearer=secret)[0] == 404
    assert http("POST", origin, "/_synapse/client/vellivex/email/verify", {**challenge, "code": "00000000"})[0] == 403
    print("PASS loopback owner-authorized account closure, idempotent receipt, session invalidation and blocked re-login")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", default=8008, type=int)
    parser.add_argument("--mailbox-port", default=8025, type=int)
    parser.add_argument("--mailbox-key-file", required=True, type=Path)
    options = parser.parse_args()
    origin = f"http://127.0.0.1:{options.port}"
    mailbox = f"http://127.0.0.1:{options.mailbox_port}"
    secret = options.mailbox_key_file.read_text().strip()
    api = "/_synapse/client/vellivex/email/"
    matrix = "/_matrix/client/v3/"

    for _ in range(90):
        try:
            status, body = http("GET", origin, "/_matrix/client/versions")
            if status == 200 and "versions" in body:
                break
        except OSError:
            pass
        time.sleep(0.3)
    else:
        raise AssertionError("Loopback Synapse did not become ready")

    email = f"alice-{secrets.token_hex(5)}@example.test"
    status, challenge = http("POST", origin, api + "request", {"email": email})
    assert status == 200 and set(challenge) == {"challenge_id"}, status
    assert http("GET", mailbox, "/" + challenge["challenge_id"])[0] == 403
    status, delivery = http("GET", mailbox, "/" + challenge["challenge_id"], bearer=secret)
    assert status == 200, status
    code = delivery["code"]
    request = {**challenge, "code": "00000000" if code != "00000000" else "11111111"}
    assert http("POST", origin, api + "verify", request)[0] == 403
    request["code"] = code
    status, verified = http("POST", origin, api + "verify", request)
    assert status == 200 and verified["expires_in_ms"] == 60000, status
    assert http("POST", origin, api + "verify", request)[0] == 403

    login = {"type": "m.login.token", "token": verified["login_token"]}
    status, session = http("POST", origin, matrix + "login", login)
    assert status == 200 and session.get("device_id") and session["user_id"].startswith("@vx_"), status
    assert email not in session["user_id"]
    assert http("POST", origin, matrix + "login", login)[0] == 403
    status, identity = http("GET", origin, matrix + "account/whoami", bearer=session["access_token"])
    assert status == 200 and identity["user_id"] == session["user_id"], status
    # End one additional session explicitly and keep the first active for the closure check.
    status, second_challenge = http("POST", origin, api + "request", {"email": f"control-{secrets.token_hex(5)}@example.test"})
    assert status == 200, status
    status, second_delivery = http("GET", mailbox, "/" + second_challenge["challenge_id"], bearer=secret)
    assert status == 200, status
    status, second_verified = http("POST", origin, api + "verify", {**second_challenge, "code": second_delivery["code"]})
    assert status == 200, status
    status, control = http("POST", origin, matrix + "login", {"type": "m.login.token", "token": second_verified["login_token"]})
    assert status == 200, status
    assert http("POST", origin, "/_synapse/client/vellivex/erasure/request",
                {"email": email, "action": "enroll"}, session["access_token"])[0] == 403
    with TemporaryDirectory() as temporary:
        fixture = Path(temporary) / "issuer"
        prepare(fixture)
        grant(options.mailbox_key_file.resolve().parent, email, fixture)
    check_owner_erasure(origin, mailbox, secret, email, session["access_token"])
    assert http("GET", origin, matrix + "account/whoami", bearer=control["access_token"])[0] == 200
    assert http("POST", origin, matrix + "logout", {}, bearer=control["access_token"])[0] == 200
    print("PASS synthetic email delivery, wrong-code denial, one-use code, one-use Matrix login token and session logout")


if __name__ == "__main__":
    main()
