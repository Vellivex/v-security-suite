#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Prepare a Personal Team project and check it unsigned. Sign only in Xcode."""
import argparse
import re
import secrets
import shutil
import subprocess
import sys

from prepare import BUILD, IOS, prepare
from verify_product import inspect, require

PROJECT = "VellivexPersonal"
PREFIX = "dev.vellivex.phone.p"


def local_identifier(directory):
    """Keep the same local identity across rebuilds. Never ask for a team or device ID."""
    if directory.is_symlink():
        raise ValueError("Invalid personal build directory")
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    marker = directory / "personal-id"
    if marker.is_symlink():
        raise ValueError("Invalid personal identifier file")
    try:
        with marker.open("x", encoding="ascii") as output:
            output.write(PREFIX + secrets.token_hex(12) + "\n")
    except FileExistsError:
        pass
    identifier = marker.read_text(encoding="ascii").strip()
    require(valid(identifier), "Invalid local identifier. Restore the original personal-id file.")
    return identifier


def valid(identifier):
    return re.fullmatch(re.escape(PREFIX) + r"[0-9a-f]{24}", identifier) is not None


def project_spec(source, identifier):
    """Reuse the application and keyboard targets. Keep test runners in the simulator project."""
    require(valid(identifier), "Invalid personal identifier")
    section = "  VellivexTests:\n"
    require(source.count("\n" + section) == 1, "Review the changed project layout")
    spec, _ = source.split("\n" + section, 1)
    require(re.findall(r"^\s*RequestsOpenAccess: (.*)$", spec, flags=re.M) == ["false"],
            "Keyboard must have no open access")
    require(spec.count("- path: Resources/vguard-indicators-v1.txt\n") == 1,
            "The verified VGuard starter list must be packaged")
    replacements = [
        ("name: Vellivex\n", "name: " + PROJECT + "\n"),
        ("    VELLIVEX_ID: com.vellivex.messenger.iphone\n", "    VELLIVEX_ID: " + identifier + "\n"),
    ]
    for before, after in replacements:
        require(spec.count(before) == 1, "Review the changed project settings")
        spec = spec.replace(before, after)
    require(re.findall(r"^  (\w+):$", spec.split("\ntargets:\n", 1)[1], flags=re.M) ==
            ["Vellivex", "VellivexKeyboard"], "Unexpected device targets")
    require(re.findall(r"^\s*PRODUCT_BUNDLE_IDENTIFIER: (\S+)$", spec, flags=re.M) ==
            ["$(VELLIVEX_ID)", "$(VELLIVEX_ID).keyboard"], "App and keyboard identifiers must be linked")
    require(re.findall(r"^\s*DEVELOPMENT_TEAM: (.*)$", spec, flags=re.M) == ['""'] and
            "CODE_SIGN_STYLE: Automatic" in spec, "Signing must be configured locally in Xcode")
    for field in ("CODE_SIGN_ENTITLEMENTS", "PROVISIONING_PROFILE", "aps-environment", "UIBackgroundModes"):
        require(field not in spec, "Unsupported device capability or provisioning setting")
    return spec + """
schemes:
  Vellivex:
    build:
      targets:
        Vellivex: all
    run:
      config: Debug
"""


def unsigned_build():
    return ["xcodebuild", "-project", PROJECT + ".xcodeproj", "-scheme", "Vellivex",
            "-configuration", "Debug", "-destination", "generic/platform=iOS",
            "-derivedDataPath", "PersonalBuild", "-skipPackageUpdates", "-jobs", "3",
            "CODE_SIGNING_ALLOWED=NO", "CODE_SIGNING_REQUIRED=NO", "DEVELOPMENT_TEAM=", "build"]


def build(prepared):
    if sys.platform != "darwin" or not shutil.which("xcodebuild"):
        raise SystemExit("Use a Mac with Xcode 26 selected to prepare this device project.")
    subprocess.run(["xcodebuild", "-version"], check=True)
    if not prepared:
        prepare()
    template = (IOS / "project.yml").read_text()
    require((BUILD / "project.yml").read_text() == template, "Run personal.py again without --prepared")
    identifier = local_identifier(IOS / ".local-signing")
    spec = BUILD / "Personal.yml"
    spec.write_text(project_spec(template, identifier))
    subprocess.run([str(BUILD / "tools/xcodegen/bin/xcodegen"), "generate", "--spec", spec.name],
                   cwd=BUILD, check=True)
    log = BUILD / "personal-device.log"
    print("Building the unsigned iPhone app and keyboard…", flush=True)
    with log.open("w") as stream:
        result = subprocess.run(unsigned_build(), cwd=BUILD, stdout=stream, stderr=subprocess.STDOUT)
    if result.returncode:
        raise SystemExit("Unsigned device build failed. Inspect build/personal-device.log locally.")
    product = BUILD / "PersonalBuild/Build/Products/Debug-iphoneos/Vellivex.app"
    inspect(product, "iPhoneOS", expected_id=identifier)
    print("PASS unsigned device preflight. The app is unsigned and has not been installed.")
    print("Open build/VellivexPersonal.xcodeproj. Choose the same Personal Team for Vellivex and VellivexKeyboard.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prepared", action="store_true", help="Use inputs prepared from this revision by Scripts/prepare.py.")
    build(parser.parse_args().prepared)
