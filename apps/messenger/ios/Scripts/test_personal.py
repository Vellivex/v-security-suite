#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Exercise device preparation offline with synthetic plist files and no signing tools."""
import contextlib
import io
from pathlib import Path
import plistlib
import tempfile
import unittest
from unittest.mock import patch

import personal
import verify_product


class PersonalTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.root = Path(root.name)
        self.identifier = personal.local_identifier(self.root / ".local-signing")
        self.template = (personal.IOS / "project.yml").read_text()

    def test_local_id_survives_rebuild_and_rejects_corruption(self):
        local = self.root / ".local-signing"
        self.assertEqual(self.identifier, personal.local_identifier(local))
        self.assertNotEqual(self.identifier, personal.local_identifier(self.root / "another"))
        (local / "personal-id").write_text("com.vellivex.messenger.iphone\n")
        with self.assertRaises(ValueError):
            personal.local_identifier(local)

    def test_symlinked_personal_files_and_directories_are_rejected(self):
        target = self.root / "target"
        target.mkdir()
        directory = self.root / "external"
        directory.symlink_to(target, target_is_directory=True)
        with self.assertRaises(ValueError):
            personal.local_identifier(directory)
        self.assertEqual(list(target.iterdir()), [])
        marker = target / "personal-id"
        marker.symlink_to(self.root / ".local-signing" / "personal-id")
        with self.assertRaises(ValueError):
            personal.local_identifier(target)

    def test_only_linked_app_and_keyboard_no_signing_or_device_access(self):
        spec = personal.project_spec(self.template, self.identifier)
        self.assertIn("name: VellivexPersonal", spec)
        self.assertIn("VELLIVEX_ID: " + self.identifier, spec)
        self.assertIn("PRODUCT_BUNDLE_IDENTIFIER: $(VELLIVEX_ID).keyboard", spec)
        self.assertIn("RequestsOpenAccess: false", spec)
        self.assertIn("Resources/vguard-indicators-v1.txt", spec)
        for old, new in [("RequestsOpenAccess: false", "RequestsOpenAccess: true"),
                         ("Resources/vguard-indicators-v1.txt", "Resources/unverified.txt")]:
            with self.subTest(field=old), self.assertRaises(ValueError):
                personal.project_spec(self.template.replace(old, new), self.identifier)
        self.assertNotIn("VellivexTests", spec)
        self.assertNotIn("VellivexUITests", spec)
        command = personal.unsigned_build()
        self.assertIn("generic/platform=iOS", command)
        self.assertIn("CODE_SIGNING_ALLOWED=NO", command)
        self.assertIn("CODE_SIGNING_REQUIRED=NO", command)
        self.assertIn("DEVELOPMENT_TEAM=", command)
        self.assertFalse(any("Provisioning" in part or "install" in part for part in command))
        for field in ["UIBackgroundModes: [voip]", "CODE_SIGN_ENTITLEMENTS: unsupported.entitlements",
                      "PROVISIONING_PROFILE: local", "DEVELOPMENT_TEAM: other"]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                personal.project_spec(self.template.replace("SWIFT_EMIT_LOC_STRINGS: NO", field), self.identifier)
        for bad in ["com.vellivex.messenger.iphone", "name\n    DEVELOPMENT_TEAM: other", "$(XCODE)"]:
            with self.assertRaises(ValueError):
                personal.project_spec(self.template, bad)

    def test_device_product_must_match_both_identifiers_and_stay_unsigned(self):
        product = self.root / "Vellivex.app"
        keyboard = product / "PlugIns/VellivexKeyboard.appex"
        keyboard.mkdir(parents=True)
        app = {"CFBundleIdentifier": self.identifier, "CFBundleExecutable": "app",
               "CFBundleSupportedPlatforms": ["iPhoneOS"], "CFBundleVersion": "1",
               "CFBundleShortVersionString": "1.0"}
        ext = dict(app, CFBundleIdentifier=self.identifier + ".keyboard", NSExtension={
            "NSExtensionPointIdentifier": "com.apple.keyboard-service",
            "NSExtensionAttributes": {"RequestsOpenAccess": False}})
        app.update(CFBundleIcons={"CFBundlePrimaryIcon": {"CFBundleIconName": "AppIcon"}})
        for field in ["Camera", "Microphone", "PhotoLibrary", "PhotoLibraryAdd", "FaceID"]:
            app["NS" + field + "UsageDescription"] = "Fixture"
        for folder in [product, keyboard]:
            (folder / "app").write_bytes(b"fixture")
        (product / "Assets.car").touch()
        resources = self.root / "build/Resources"
        for asset in ("messenger-call/media-library.js", "messenger-call/conference.html", "messenger-check/index.html", "messenger-check/probe.js", "vguard-indicators-v1.txt", "protocol.js", "crypto.js",
                      "messenger-hardened-issuer.spki.b64", "libsignal-AGPL-3.0.txt",
                      *(f"reaction-gifs/{n}.gif" for n in range(10))):
            for folder in [resources, product]:
                (folder / asset).parent.mkdir(parents=True, exist_ok=True)
                (folder / asset).write_bytes(b"test resource")

        def check(apple=app, extension=ext, expected=self.identifier, arch="arm64"):
            (product / "Info.plist").write_bytes(plistlib.dumps(apple))
            (keyboard / "Info.plist").write_bytes(plistlib.dumps(extension))
            with patch.object(verify_product, "__file__", str(self.root / "Scripts/verify_product.py")), \
                 patch.object(verify_product.subprocess, "check_output", return_value=arch), \
                 contextlib.redirect_stdout(io.StringIO()):
                verify_product.inspect(product, "iPhoneOS", expected_id=expected)

        check()
        for args in [dict(expected="com.vellivex.messenger.iphone"), dict(arch="x86_64"),
                     dict(extension=dict(ext, CFBundleIdentifier="wrong.keyboard")),
                     dict(extension=dict(ext, CFBundleVersion="2")),
                     dict(apple=dict(app, UIBackgroundModes=["voip"])),
                     dict(apple=dict(app, NSCameraUsageDescription=""))]:
            with self.subTest(args=tuple(args)), self.assertRaises(ValueError):
                check(**args)
        for path in [product / "embedded.mobileprovision", keyboard / "_CodeSignature"]:
            path.touch()
            with self.assertRaises(ValueError):
                check()
            path.unlink()
        for folder in [product, resources]:
            gif = folder / "reaction-gifs/0.gif"
            gif.unlink()
            with self.assertRaises(ValueError):
                check()
            gif.write_bytes(b"test resource")
        catalogue = "vguard-indicators-v1.txt"
        for folder in [product, resources]:
            (folder / catalogue).unlink()
            with self.assertRaises(ValueError):
                check()
            (folder / catalogue).write_bytes(b"test resource")
        (product / "protocol.js").write_bytes(b"modified")
        with self.assertRaises(ValueError):
            check()


if __name__ == "__main__":
    unittest.main()
