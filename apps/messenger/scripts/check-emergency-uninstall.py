"""Confirm Android's uninstall dialog on the disposable English-language API 35 emulator."""

import re
import sqlite3
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree


def wait_for(read, label, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = read()
        if result:
            return result
        time.sleep(1)
    raise RuntimeError(f"Timed out waiting for {label}")


def main():
    adb, database = sys.argv[1:]
    package = "com.vellivex.messenger.alpha"
    target = [adb, "-s", "emulator-5554", "shell"]

    def shell(*args):
        return subprocess.run([*target, *args], capture_output=True, text=True, timeout=20, check=True).stdout.strip()

    assert shell("getprop", "ro.kernel.qemu") == "1"
    assert shell("pm", "path", package).startswith("package:")
    def nodes():
        try:
            shell("uiautomator", "dump", "/data/local/tmp/vellivex-uninstall.xml")
            return list(ElementTree.fromstring(shell("cat", "/data/local/tmp/vellivex-uninstall.xml")).iter("node"))
        except (ElementTree.ParseError, subprocess.SubprocessError):
            return []

    if database == "--pending-offline":
        def pending_after_restart():
            labels = {node.get("text") for node in nodes() if node.get("package") == package}
            if "Account deletion pending" not in labels:
                return False
            assert labels.isdisjoint({"Messages", "Uninstall Messenger", "Messenger is locked",
                                      "Continue with email", "Account deletion confirmed"})
            return True

        wait_for(pending_after_restart, "pending deletion after an offline cold start", 60)
        print("PASS offline cold start preserves pending deletion with no chat, App Lock or uninstall action", flush=True)
        return

    # Read only the newly created fixture. No activity is launched until the background worker
    # has closed its own synthetic account whilst its correspondent remains active.
    with sqlite3.connect(Path(database).resolve().as_uri() + "?mode=ro", uri=True) as db:
        def receiver_closed():
            rows = db.execute("SELECT deactivated FROM users WHERE name GLOB '@vx_*:vellivex-dev.local'").fetchall()
            return sorted(int(value or 0) for value, in rows) == [0, 1]

        wait_for(receiver_closed, "background closure after reconnect", 240)
    print("PASS server observed exactly one deactivated synthetic account after reconnect with Messenger closed", flush=True)

    def tap(node):
        left, top, right, bottom = map(int, re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds")).groups())
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def open_prompt():
        for node in nodes():
            if node.get("package") == package and node.get("text") == "Uninstall Messenger":
                tap(node)
                return True
            if is_system_button(node, "Cancel"):
                return True
        return False

    def is_system_button(node, *labels):
        return (node.get("package") in {"com.android.packageinstaller", "com.google.android.packageinstaller",
                                        "com.android.permissioncontroller", "com.google.android.permissioncontroller"}
                and node.get("text", "").casefold() in {s.casefold() for s in labels}
                and node.get("clickable") == "true")

    def choose(accept):
        def system_controls():
            dialog = nodes()
            cancel = next((n for n in dialog if is_system_button(n, "Cancel")), None)
            yes = next((n for n in dialog if is_system_button(n, "OK", "Uninstall")), None)
            return (cancel, yes) if cancel is not None and yes is not None else None

        buttons = wait_for(system_controls, "Android package installer confirmation", 40)
        tap(buttons[int(accept)])

    shell("am", "start", "-W", "-n", f"{package}/com.vellivex.messenger.MainActivity")
    choose(False)
    wait_for(lambda: any(node.get("package") == package and node.get("text") == "Account deletion confirmed"
                         for node in nodes()), "completed Messenger screen after cancelling uninstall", 40)
    assert shell("pm", "path", package).startswith("package:")
    print("PASS Android cancellation preserved Messenger", flush=True)
    wait_for(open_prompt, "retrying uninstall from completed account", 60)
    choose(True)
    wait_for(lambda: "package:" + package not in shell("pm", "list", "packages", package).splitlines(),
             "removal after Android confirmation", 30)
    print("PASS Android removed the disposable Messenger installation only after confirmation", flush=True)


if __name__ == "__main__":
    main()
