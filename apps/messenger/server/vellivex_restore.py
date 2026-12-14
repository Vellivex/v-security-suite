# SPDX-License-Identifier: GPL-3.0-or-later
"""Apply trusted account-closure receipts before starting the Messenger listener."""

import argparse
import fcntl
import os
from pathlib import Path
from types import SimpleNamespace

from synapse.app.homeserver import create_homeserver
from synapse.config.homeserver import HomeServerConfig
from twisted.internet import defer, task

from vellivex_email_auth import EmailCodeModule
from vellivex_erasure import AccountErasure


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config-path", required=True, type=Path)
    args = parser.parse_args()
    config = HomeServerConfig.load_config("Messenger restore", ["--config-path", str(args.config_path)])
    settings, = [options for module, options in config.modules.loaded_modules if module is EmailCodeModule]
    state = settings["state"]
    if not state.restored_closures():
        return

    async def reconcile(reactor):
        # Set up the pinned Synapse data stores and lifecycle handlers only.
        # Never start its HTTP listeners, the mail service or billing jobs here.
        config.server.listeners = []
        server = create_homeserver(config, reactor=reactor)
        server.setup()
        module = SimpleNamespace(api=server.get_module_api(), state=state, dev=settings["dev"])
        await AccountErasure(module, offline=True).reconcile_restored()

    with state.database.with_suffix(".restore-lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        task.react(lambda reactor: defer.ensureDeferred(reconcile(reactor)))


if __name__ == "__main__":
    main()
