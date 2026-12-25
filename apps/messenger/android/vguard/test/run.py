"""Run the actual Messenger-adapted engine using VGuard's deterministic Android doubles."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
adapter = here.parent
upstream = adapter.parents[2] / "vguard"
doubles = upstream / "tests/adversarial/stubs"


def run(*args):
    subprocess.run(list(map(str, args)), check=True)


with tempfile.TemporaryDirectory() as temporary:
    temp = Path(temporary)
    run(sys.executable, adapter / "prepare.py", upstream / "app/src/main/java/app/vguard/firewall", temp / "engine")
    src = temp / "stubs"
    shutil.copytree(doubles, src)
    host = src / "com/vellivex/messenger"
    host.mkdir(parents=True)
    (host / "MainActivity.java").write_text("package com.vellivex.messenger; public class MainActivity {}")
    (host / "R.java").write_text("package com.vellivex.messenger; public class R { public static class drawable { public static final int ic_messenger_notification = 1; } }")
    (host / "MessengerGuardGate.java").write_text("""package com.vellivex.messenger;
        public class MessengerGuardGate {
            public static long expires = System.currentTimeMillis() / 1000 + 600;
            public static int installs, ended;
            public static void newApp(android.content.Context context) { installs++; }
            public static void serviceEnded(android.content.Context context) { ended++; }
            public static long activeUntil(android.content.Context context) { return expires; }
        }""")
    (src / "android/os/Handler.java").write_text("""package android.os;
        import testsupport.FakeAndroid;
        public final class Handler {
            private static Runnable delayed;
            public Handler(Looper looper) { }
            public boolean post(Runnable action) { FakeAndroid.mainQueue.add(action); return true; }
            public boolean postDelayed(Runnable action, long ms) { delayed = action; return true; }
            public void removeCallbacks(Runnable action) {
                if (delayed == action) delayed = null;
                FakeAndroid.mainQueue.removeIf(r -> r == action);
            }
            public static void runDelayed() { Runnable action = delayed; delayed = null; if (action != null) action.run(); }
        }""")
    classes = temp / "classes"
    classes.mkdir()
    tests = [here / "GuardRoutingTest.java", upstream / "tests/adversarial/RevocationRaceTests.java",
             upstream / "tests/adversarial/PackageIdentityRaceTests.java"]
    run("javac", "-d", classes, *sorted(src.rglob("*.java")), *sorted((temp / "engine").rglob("*.java")), *tests)
    for test in tests:
        run("java", "-cp", classes, "app.vguard.firewall." + test.stem)
