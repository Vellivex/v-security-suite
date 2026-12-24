"""Check a signed Android update through the stock app drawer on a disposable emulator."""
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree

APP = "com.vellivex.messenger.alpha"
ENTRY = "com.vellivex.messenger.MainActivity"
INTENT = ("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", APP)
SERIAL = "emulator-5554"
ADB = [str(Path(os.environ.get("ANDROID_HOME", "")) / "platform-tools/adb"), "-s", SERIAL]


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def adb(*args, timeout=40):
    result = subprocess.run([*ADB, *args], text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    require(result.returncode == 0, "Device command failed during " + " ".join(args[:2]))
    return result.stdout.strip()


def shell(*args):
    return adb("shell", *args)


def eventually(check, seconds, label):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if check():
            return
        time.sleep(1)
    raise RuntimeError("Timed out waiting for " + label)


def boot():
    def ready():
        try:
            return shell("getprop", "sys.boot_completed") == "1"
        except (RuntimeError, subprocess.TimeoutExpired):
            return False
    eventually(ready, 320, "emulator boot")
    require(shell("getprop", "ro.kernel.qemu") == "1", "Requires the isolated Android emulator")
    require(shell("am", "get-current-user") == "0", "Unexpected emulator profile")
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(3)


def valid_entry(output):
    return output.strip().splitlines()[-1:] == [APP + "/" + ENTRY]


def present(enabled, disabled, resolved):
    target = "package:" + APP
    require(target in enabled.splitlines(), "Vellivex missing from the enabled package list")
    require(target not in disabled.splitlines(), "Vellivex appeared in the disabled package list")
    require(valid_entry(resolved), "No matching MAIN/LAUNCHER entry")


def inspect(version, phase):
    present(shell("pm", "list", "packages", "-e", "--user", "0", APP),
            shell("pm", "list", "packages", "-d", "--user", "0", APP),
            shell("cmd", "package", "resolve-activity", "--brief", "--user", "0", *INTENT))
    dump = shell("dumpsys", "package", APP)
    require(re.search(r"\bversionCode=" + str(version) + r"\b", dump), "Incorrect installed version")
    info = re.search(r"(?m)^\s*User 0: (.*)$", dump)
    require(info and all(k in info[1].split() for k in ("installed=true", "hidden=false", "suspended=false")),
            "Profile package state is inconsistent")
    require(re.search(r"\benabled=(?:0|1)\b", info[1]), "Package is not default or enabled")
    installed = re.search(r"(?m)^\s*firstInstallTime=(.+)$", dump)
    uid = shell("pm", "list", "packages", "-U", "--user", "0", APP)
    require(installed and "uid:" in uid, "Missing installation identity")
    print(f"PASS {phase} Alpha {version} enabled, visible, unsuspended and resolves MAIN/LAUNCHER", flush=True)
    return installed[1], uid


def icon_location(nodes, home, width, height):
    for node in nodes:
        if node.get("package") != home or node.get("enabled") != "true":
            continue
        if "Vellivex" not in (node.get("text"), node.get("content-desc")):
            continue
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if not bounds:
            continue
        left, top, right, bottom = map(int, bounds.groups())
        if 0 <= left < right <= width and 0 <= top < bottom <= height and bottom - top >= 30:
            return str((left + right) // 2), str((top + bottom) // 2)
    return None


def is_foreground(activities, windows):
    component = r"(?<![\w.])" + re.escape(APP + "/" + ENTRY) + r"(?=[ }]|$)"
    current = [line for line in windows.splitlines()
               if re.match(r"^\s*mCurrentFocus\s*=\s*Window\{", line)]
    if current:
        return any(re.search(component, line) for line in current)
    # Never accept historical records such as mLastResumedActivity.
    active = r"^\s*(?:topResumedActivity|mResumedActivity|ResumedActivity)\s*[:=]\s*ActivityRecord\{"
    return any(re.match(active, line) and re.search(component, line)
               for line in activities.splitlines())


def open_from_drawer(phase):
    home = shell("cmd", "package", "resolve-activity", "--brief", "--user", "0",
                 "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME").splitlines()[-1].split("/")[0]
    require(home and home != APP, "Missing stock Home activity")
    width, height = map(int, re.findall(r"(\d+)x(\d+)", shell("wm", "size"))[-1])
    def swipe():
        shell("input", "swipe", str(width // 2), str(height * 3 // 4),
              str(width // 2), str(height // 5), "340")
    def find():
        doc = "/data/local/tmp/tools-launcher.xml"
        try:
            if "dumped" not in shell("uiautomator", "dump", doc).lower():
                return None
            xml = ElementTree.fromstring(shell("cat", doc))
            return icon_location(xml.iter("node"), home, width, height)
        except (ElementTree.ParseError, RuntimeError, subprocess.TimeoutExpired):
            return None
    def drawer_icon(attempt):
        # Swipe from Home. On recent launchers the all-apps key can enter search
        # with a keyboard overlapping the last row. Scroll the grid before tapping.
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(1)
        if attempt == 2:
            shell("input", "keyevent", "KEYCODE_ALL_APPS")
        else:
            swipe()
        time.sleep(2)
        for scroll in range(5):
            xy = find()
            if xy and (int(xy[1]) < height * 0.85 or scroll >= 2):
                if xy == find():
                    return xy
            swipe()
            time.sleep(1)
        return None

    def foreground():
        return is_foreground(shell("dumpsys", "activity", "activities"), shell("dumpsys", "window", "displays"))

    # A first launcher animation can change the position of the row before the tap.
    # Never use a direct component launch, change package state or accept a prompt.
    for attempt in range(3):
        xy = drawer_icon(attempt)
        if not xy and attempt < 2:
            continue
        require(xy, "Vellivex icon missing from the app drawer at " + phase)
        print("Tapping drawer entry", xy, "on", width, height, flush=True)
        shell("input", "tap", *xy)
        try:
            eventually(foreground, 12, "tap to resume Vellivex")
            break
        except RuntimeError:
            windows = shell("dumpsys", "window", "displays")
            focus = next((line.strip() for line in windows.splitlines() if "mCurrentFocus=" in line), "")
            print("Emulator focus after tap:", focus[:200], flush=True)
            top = shell("dumpsys", "activity", "activities")
            for line in top.splitlines():
                if ("resumed" in line.lower() or APP in line) and "ActivityRecord{" in line:
                    print("Emulator activity:", line.strip()[:180], flush=True)
            if attempt == 2 or home + "/" not in focus:
                raise
            # Reopen the drawer only after a missed tap with Home still focused.
            # A crash or a package being disabled must never be masked by a retry.
            crash = shell("logcat", "-b", "crash", "-d", "-t", "100")
            require(APP not in crash, "Vellivex crashed during launch")
            present(shell("pm", "list", "packages", "-e", "--user", "0", APP),
                    shell("pm", "list", "packages", "-d", "--user", "0", APP),
                    shell("cmd", "package", "resolve-activity", "--brief", "--user", "0", *INTENT))
    time.sleep(3)
    require(foreground() and shell("pidof", APP), "Vellivex did not stay open after tapping its icon")
    print("PASS " + phase + " app drawer icon tapped and Vellivex resumed", flush=True)
    # Keep the final, verified window visible for the secure capture comparison.
    if phase != "after reboot":
        shell("input", "keyevent", "KEYCODE_HOME")


def run():
    require(os.getenv("QA_RUNNER_ENVIRONMENT") == "github-hosted" and os.getenv("GITHUB_REPOSITORY") == "Vellivex/v-security-suite",
            "Disposable runner required")
    old, new, previous, target = sys.argv[1:]
    require(previous.isdecimal() and target.isdecimal() and int(previous) < int(target), "Bad version pair")
    boot()
    require("package:" + APP not in shell("pm", "list", "packages", APP).splitlines(), "Expected a clean emulator")
    require("Success" in adb("install", old, timeout=160), "Previous version did not install")
    original = inspect(previous, "before")
    open_from_drawer("before")
    require("Success" in adb("install", "-r", new, timeout=160), "Update failed")
    require(inspect(target, "immediate") == original, "Installation identity changed")
    time.sleep(15)
    require(inspect(target, "settled") == original, "Installation identity changed")
    open_from_drawer("after update")
    before = shell("settings", "get", "global", "boot_count")
    adb("reboot", timeout=25)
    time.sleep(8)
    boot()
    require(before != shell("settings", "get", "global", "boot_count"), "Restart not observed")
    require(inspect(target, "after reboot") == original, "Installation identity changed on reboot")
    open_from_drawer("after reboot")
    require(inspect(target, "final") == original, "Installation identity changed after launch")
    print("PASS app UID and first install time retained without touching enabled settings")


if __name__ == "__main__":
    run()
