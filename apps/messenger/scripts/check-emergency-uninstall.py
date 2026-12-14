"""Confirm Android's uninstall dialog on the disposable English-language API 35 emulator."""

import re
import sqlite3
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree

CLOSURE_CONFIRMED = "Account closure confirmed"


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

    def tap(node):
        left, top, right, bottom = map(int, re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds")).groups())
        shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def app_nodes():
        return [node for node in nodes() if node.get("package") == package]

    def pending():
        labels = {node.get("text") for node in app_nodes()}
        if "Account deletion pending" not in labels:
            return False
        assert labels.isdisjoint({"Messages", "Uninstall Messenger", "Messenger is locked",
                                  "Continue with email", CLOSURE_CONFIRMED})
        return True

    def open_app():
        assert "Status: ok" in shell("am", "start", "-W", "-n", f"{package}/com.vellivex.messenger.MainActivity")

    if database == "--trigger-offline":
        assert "DEBUGGABLE" in shell("dumpsys", "package", package)
        mappings = subprocess.check_output([adb, "-s", "emulator-5554", "reverse", "--list"], text=True)
        assert "tcp:8008" not in mappings
        shell("logcat", "-b", "crash", "-b", "events", "-c")
        open_app()
        wait_for(lambda: any(n.get("text") == "Messenger is locked" for n in app_nodes()), "ordinary App Lock", 60)
        process = shell("pidof", package)
        assert re.fullmatch(r"[0-9]+", process)
        fields = wait_for(lambda: [n for n in app_nodes() if n.get("class") == "android.widget.EditText"],
                          "synthetic fixture PIN field", 30)
        assert len(fields) == 1
        tap(fields[0])
        # The companion instrumentation enrolls this code only on its new loopback account.
        shell("input", "text", "635271")
        unlock = wait_for(lambda: [n for n in app_nodes() if n.get("text") == "Unlock"],
                          "ordinary unlock action", 30)
        tap(unlock[0])
        wait_for(pending, "actual offline emergency trigger", 60)
        shell("input", "keyevent", "KEYCODE_HOME")

        def home_visible():
            view = nodes()
            return bool(view) and all(n.get("package") != package for n in view)

        wait_for(home_visible, "returning to Android Home", 40)
        open_app()
        wait_for(pending, "returning to the foreground while offline", 60)
        assert shell("pidof", package) == process, "Messenger process changed during offline foreground/background transitions"
        assert "FATAL EXCEPTION" not in shell("logcat", "--pid=" + process, "-b", "crash", "-d")
        events = shell("logcat", "-b", "events", "-d", "-s", "am_anr:I", "am_crash:I")
        assert package not in events, "Android recorded a Messenger crash or ANR during emergency deletion"
        print("PASS actual App Lock PIN triggered offline deletion and survived Android Home and reopen without crash or ANR", flush=True)
        return

    if database == "--pending-offline":
        wait_for(pending, "pending deletion after an offline cold start", 60)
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
    wait_for(lambda: any(node.get("package") == package and node.get("text") == CLOSURE_CONFIRMED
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
