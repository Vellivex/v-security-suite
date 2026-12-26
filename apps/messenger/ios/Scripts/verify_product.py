#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Verify the built iPhone and keyboard bundles. Never touch a device or user profile."""
import argparse
from pathlib import Path
import plistlib
import subprocess


def require(ok, label):
    if not ok:
        raise ValueError(label)


def inspect(product, platform, *, expected_id="com.vellivex.messenger.iphone"):
    personal = expected_id != "com.vellivex.messenger.iphone"

    def plist(directory):
        with (directory / "Info.plist").open("rb") as stream:
            info = plistlib.load(stream)
        require(info["CFBundleSupportedPlatforms"] == [platform], "Unexpected product platform")
        if personal:
            require(platform == "iPhoneOS", "Expected physical device frameworks")
            require(not info.get("UIBackgroundModes"), "Background capabilities are disabled")
            require(not (directory / "embedded.mobileprovision").exists(), "Unexpected provisioning profile")
            require(not (directory / "_CodeSignature").exists(), "Expected unsigned app and keyboard")
        binary = directory / info["CFBundleExecutable"]
        require(binary.is_file() and binary.stat().st_size > 0, "Missing executable")
        if platform == "iPhoneOS":
            arches = subprocess.check_output(["xcrun", "lipo", "-archs", str(binary)], text=True).split()
            require("arm64" in arches, "Missing arm64 device executable")
        return info

    app = plist(product)
    require(app["CFBundleIdentifier"] == expected_id, "Unexpected app")
    require(not app.get("NSAppTransportSecurity", {}).get("NSAllowsArbitraryLoads"), "Transport policy changed")
    for name in ("NSCameraUsageDescription", "NSMicrophoneUsageDescription", "NSPhotoLibraryUsageDescription",
                 "NSPhotoLibraryAddUsageDescription", "NSFaceIDUsageDescription"):
        require(app.get(name, "").strip(), "Missing permission disclosure")
    require((product / "Assets.car").is_file(), "Missing app asset catalogue")
    require(app.get("CFBundleIcons", {}).get("CFBundlePrimaryIcon", {}).get("CFBundleIconName") == "AppIcon", "Missing launcher icon")
    extensions = list((product / "PlugIns").glob("*.appex"))
    require(len(extensions) == 1, "Unexpected extensions")
    keyboard = plist(extensions[0])
    require(keyboard["CFBundleIdentifier"] == app["CFBundleIdentifier"] + ".keyboard", "Keyboard identifier")
    for key in ("CFBundleVersion", "CFBundleShortVersionString"):
        require(app.get(key) and keyboard.get(key) == app[key], "App and keyboard versions differ")
    extension = keyboard["NSExtension"]
    require(extension["NSExtensionPointIdentifier"] == "com.apple.keyboard-service", "Keyboard extension type")
    require(extension["NSExtensionAttributes"].get("RequestsOpenAccess") is False, "Keyboard must have no open access")
    resources = Path(__file__).resolve().parents[1] / "build" / "Resources"
    for name in ("messenger-call/media-library.js", "messenger-call/conference.html", "messenger-check/index.html", "messenger-check/probe.js", "vguard-indicators-v1.txt", "protocol.js", "crypto.js",
                 "messenger-hardened-issuer.spki.b64", "libsignal-AGPL-3.0.txt"):
        require((resources / name).is_file(), "Missing prepared resource " + name)
    require(len(list((resources/"reaction-gifs").glob("*.gif"))) == 10, "Missing reaction files")
    for item in resources.rglob("*"):
        if item.is_file() and not item.name.startswith("."):
            output = product / item.relative_to(resources)
            require(output.is_file() and item.read_bytes() == output.read_bytes(), "Missing or changed packaged resource " + item.name)
    print("PASS", platform, "app and keyboard executables, permissions, offline keyboard and exact bundled resources")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product", type=Path)
    parser.add_argument("platform", choices=("iPhoneSimulator","iPhoneOS"))
    args = parser.parse_args()
    inspect(args.product, args.platform)
