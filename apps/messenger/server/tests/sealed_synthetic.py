# SPDX-License-Identifier: GPL-3.0-or-later
"""Run an integration-test client against two disposable Synapse accounts on loopback."""
import os
from pathlib import Path
import subprocess
import sys
import threading

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from test_sealed_live import LocalDelivery
from vellivex_sealed import Application, Mailboxes, Server


def run(command):
    if not command:
        raise SystemExit("Supply the integration test executable and arguments")
    fixture = LocalDelivery()
    try:
        fixture.setUp()
        state = fixture.state / "client-test"
        state.mkdir(mode=0o700)
        with Server(Application(Mailboxes.init(state), fixture.matrix), 0) as server:
            env = dict(os.environ, SEALED_LOOPBACK_BASE=f"http://127.0.0.1:{server.server_port}")
            for label in ("A", "B"):
                session = fixture.login("integration-" + label.lower())
                for field, name in (("TOKEN", "access_token"), ("USER", "user_id"), ("DEVICE", "device_id")):
                    env["SEALED_" + label + "_" + field] = session[name]
            thread = threading.Thread(target=server.serve_forever)
            thread.start()
            try:
                return subprocess.run(command, env=env, timeout=120).returncode
            finally:
                server.shutdown()
                thread.join()
    finally:
        fixture.doCleanups()


if __name__ == "__main__":
    sys.exit(run(sys.argv[1:]))
