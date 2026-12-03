"""Drive the system fingerprint wizard and prompt on a disposable Android 15 AVD."""
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path
import os

def run(*cmd, check=True):
    return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, check=check, timeout=35).stdout

def adb(*args, check=True):
    return run("adb", "-s", "emulator-5554", *args, check=check).strip()

def ui():
    path = "/data/local/tmp/biometric-wizard.xml"
    if "dumped" not in adb("shell", "uiautomator", "dump", path, check=False).lower():
        return []
    try:
        return list(ET.fromstring(adb("shell", "cat", path)).iter("node"))
    except ET.ParseError:
        return []

def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))

def scan():
    adb("emu", "finger", "touch", "1")
    time.sleep(0.4)
    adb("emu", "finger", "remove", "1", check=False)

def enroll():
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    adb("shell", "locksettings", "set-pin", "2057")
    adb("shell", "am", "start", "-W", "-a", "android.settings.FINGERPRINT_ENROLL")
    deadline = time.monotonic() + 150
    while time.monotonic() < deadline:
        nodes = ui()
        labels = {node.get("text", "").strip().lower(): node for node in nodes}
        if "done" in labels and any("fingerprint" in label for label in labels):
            tap(labels["done"])
            print("Android fingerprint enrolment wizard completed", flush=True)
            return
        if any(n.get("password") == "true" or n.get("class") == "android.widget.EditText" for n in nodes):
            adb("shell", "input", "text", "2057")
            adb("shell", "input", "keyevent", "KEYCODE_ENTER")
        else:
            action = next((labels[s] for s in ("i agree", "agree", "more", "next", "continue", "accept")
                           if s in labels and labels[s].get("enabled") == "true"), None)
            if action is not None:
                tap(action)
            else:
                scan()
        time.sleep(0.35)
    raise RuntimeError("Fingerprint enrolment wizard did not reach Done: " + str(sorted(labels)))

def test_app():
    adb("logcat", "-c")
    runner = "com.vellivex.messenger.alpha.test/androidx.test.runner.AndroidJUnitRunner"
    with subprocess.Popen(["adb", "-s", "emulator-5554", "shell", "am", "instrument", "-w", "-e", "class",
                           "com.vellivex.messenger.MessengerBiometricAvdTest", runner], text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as task:
        cancelled = False
        deadline = time.monotonic() + 150
        while task.poll() is None and time.monotonic() < deadline:
            log = adb("logcat", "-d", "-s", "VellivexBioQA:I", "*:S")
            if "SCAN_ENROLLED_FINGER" in log:
                scan()
            elif "CANCEL_PROMPT" in log and not cancelled:
                # Wait for the real system prompt before using the negative action.
                action = next((n for n in ui() if n.get("text","").lower() == "use messenger pin"), None)
                if action is not None:
                    tap(action)
                    cancelled = True
            time.sleep(0.7)
        if task.poll() is None:
            task.kill()
        out = task.communicate(timeout=20)[0]
        print(out, flush=True)
        log = adb("logcat", "-d", "-s", "VellivexBioQA:I", "*:S")
        print(log, flush=True)
        assert cancelled and "GATE_OPEN_AFTER_SCAN" in log and "OK (1 test)" in out and task.returncode == 0

if __name__ == "__main__":
    adb("wait-for-device")
    for _ in range(150):
        if adb("shell", "getprop", "sys.boot_completed") == "1":
            break
        time.sleep(2)
    else:
        raise RuntimeError("Emulator did not boot")
    enroll()
    root = Path("apps/messenger/android/app/build/outputs/apk")
    adb("install", "-t", str(next(p for p in (root / "debug").glob("*.apk") if "x86_64" in p.name)))
    adb("install", "-t", str(next((root / "androidTest" / "debug").glob("*.apk"))))
    test_app()
