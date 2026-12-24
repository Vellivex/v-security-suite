"""Negative cases for the signed launcher test. No device, settings or user records."""
import runpy
import unittest
from pathlib import Path

module = runpy.run_path(str(Path(__file__).resolve().parents[1] / "check-launcher-upgrade.py"))
present, location = module["present"], module["icon_location"]
package, entry = module["APP"], module["ENTRY"]
line, component = "package:" + package, package + "/" + entry


class LauncherChecks(unittest.TestCase):
    def test_normal_entry(self):
        present("package:another.app\n" + line, "", "priority=0\n" + component)

    def test_active_app_required(self):
        foreground = module["is_foreground"]
        self.assertTrue(foreground("topResumedActivity=ActivityRecord{x u0 " + component + " t8}", ""))
        self.assertTrue(foreground("", "mCurrentFocus=Window{a u0 " + component + "}"))
        self.assertFalse(foreground("Hist #1 ActivityRecord{x u0 " + component + "}", "mCurrentFocus=Window{a u0 home/ui}"))
        self.assertFalse(foreground("", "mCurrentFocus=Window{a u0 " + component + "Extra}"))
        self.assertFalse(foreground("", "mFocusedApp=ActivityRecord{x u0 " + component + "}"))

    def test_stale_or_background_records_do_not_prove_launch(self):
        foreground = module["is_foreground"]
        home = "mCurrentFocus=Window{a u0 home/ui}"
        record = "ActivityRecord{x u0 " + component + " t8}"
        self.assertTrue(foreground("    mResumedActivity: " + record, ""))
        self.assertFalse(foreground("mLastResumedActivity=" + record, ""))
        self.assertFalse(foreground("mLastResumedActivity=" + record, home))
        self.assertFalse(foreground("topResumedActivity=" + record, home))
        self.assertFalse(foreground("", "mCurrentFocus=Window{a u0 other." + component + "}"))

    def test_disabled_package(self):
        with self.assertRaises(RuntimeError):
            present("", line, component)
        with self.assertRaises(RuntimeError):
            present(line, line, component)

    def test_unresolvable(self):
        for result in ("", "No activity found", component + "Different", "other/" + entry):
            with self.assertRaises(RuntimeError):
                present(line, "", result)

    def test_not_a_substring(self):
        with self.assertRaises(RuntimeError):
            present(line + ".debug", "", component)

    def test_exact_enabled_launcher_label(self):
        obj = {"package": "home", "enabled": "true", "text": "Vellivex", "bounds": "[12,80][112,180]"}
        self.assertEqual(location([obj], "home", 350, 700), ("62", "130"))
        for diff in ({"enabled": "false"}, {"package": "another"}, {"text": "Vellivex Plus"},
                     {"bounds": "[2,6][10,8]"}, {"bounds": "[20,50][1080,2200]"}):
            self.assertIsNone(location([{**obj, **diff}], "home", 350, 700))


if __name__ == "__main__":
    unittest.main()
