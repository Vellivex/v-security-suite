#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline production key setup and Android candidate checks. Never publish."""
from __future__ import annotations
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

ALPHA_CERT = "3aac05cadcd0cb90dff2474118586d537ce45cf177f237aa90a84a6ed3400df2"
APP = "com.vellivex.messenger"
KEY_ALIAS = "vellivex-production"
ROOT = Path(__file__).resolve().parents[3]

def require(condition, message):
    if not condition:
        raise ValueError(message)

def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def digest(value):
    require(re.fullmatch("[0-9a-f]{64}", value), "Expected a lowercase SHA-256 value")
    return value

def provision(location):
    require(not os.environ.get("CI") and sys.stdin.isatty() and sys.stdout.isatty(),
            "Use an interactive terminal on the owner's offline signing machine")
    target = location.expanduser().resolve()
    require(not target.is_relative_to(ROOT), "Keep the keystore outside the repository")
    require(not target.exists() and target.parent.is_dir(), "Use a new private directory")
    os.umask(0o077)
    target.mkdir(mode=0o700)
    key = target / "messenger.p12"
    subprocess.run(["keytool","-genkeypair","-storetype","PKCS12","-keystore",str(key),
                    "-alias",KEY_ALIAS,"-keyalg","RSA","-keysize","4096","-validity","12000",
                    "-dname","CN=Vellivex Messenger Production, O=Vellivex"],check=True)
    require(key.is_file() and not key.is_symlink() and key.stat().st_mode & 0o077 == 0,
            "Check keystore access locally")
    cert = target / "messenger-public.cer"
    subprocess.run(["keytool","-exportcert","-keystore",str(key),"-alias",KEY_ALIAS,"-file",str(cert)],check=True)
    print("Production certificate SHA-256", sha(cert))

def require_package(badging, prior):
    m = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badging, re.M)
    require(m and m[1] == APP and 0 <= prior < int(m[2]) and 'alpha' not in m[3].lower(),
            "Wrong channel, package or non-increasing build number")
    require("application-debuggable" not in badging and "application-testOnly" not in badging and
            "android.permission.REQUEST_INSTALL_PACKAGES" not in badging and
            "android.permission.INSTALL_PACKAGES" not in badging, "Unexpected installation capability or debug build")

def require_signer(report, pin):
    require(digest(pin) != ALPHA_CERT, "Alpha signer is forbidden")
    require(re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)$",report,re.M)==[pin],
            "Unexpected signer or additional signer")
    require("Android Debug" not in report and
            re.search(r"^Verified using v2 scheme .*: true$",report,re.M) and
            re.search(r"^Verified using v3 scheme .*: true$",report,re.M),
            "Require production signing with Android v2 and v3 verification")

def payload(path):
    with zipfile.ZipFile(path) as bundle:
        records = {}
        for item in bundle.infolist():
            name = item.filename
            require(name and not name.startswith('/') and '..' not in name.split('/') and
                    name not in records, "Invalid archive member")
            with bundle.open(item) as stream:
                records[name] = hashlib.file_digest(stream,'sha256').hexdigest()
        require({'AndroidManifest.xml','classes.dex'} <= records.keys(), "Incomplete application")
        return records

def verify_pair(unsigned, signed, expected, pin, prior, tools):
    require(sha(unsigned) == digest(expected), "Different unsigned candidate")
    # Only APK signing blocks are allowed. With minSdk 26 no v1 files are needed.
    require(payload(unsigned) == payload(signed), "The signed application contents differ")
    report = subprocess.check_output([tools/"apksigner","verify","--verbose","--print-certs",signed], text=True)
    require_signer(report,pin)
    require_package(subprocess.check_output([tools/"aapt","dump","badging",signed],text=True),prior)
    print("Verified candidate SHA-256",sha(signed))

def require_review(pr, reviews, commit, reviewer, initiator):
    # A recommendation from the same account, even in a new AI chat, cannot count.
    title = pr.get("title")
    require(isinstance(title, str) and re.search(r"\bproduction release\b", title, re.IGNORECASE),
            "Expected a production release pull request")
    require(re.fullmatch(r"[0-9a-f]{40}",commit) and pr["head"]["sha"] == commit and
            pr["base"]["repo"]["full_name"] == pr["head"]["repo"]["full_name"] == "Vellivex/v-security-suite" and
            pr["base"]["ref"] == "main" and pr["draft"] is False and pr["state"] == "open",
            "Expected an open in-repository production PR for this exact commit")
    require(all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9-]{0,38}", name) for name in (reviewer, initiator)),
            "Set valid approver and operator accounts")
    require(reviewer.lower() not in {pr["user"]["login"].lower(),initiator.lower()},
            "A different reviewer must approve")
    actions = [r for r in reviews if r["user"]["login"].lower() == reviewer.lower() and
               r["user"]["type"] == "User" and r["state"] in {"APPROVED","CHANGES_REQUESTED","DISMISSED"}]
    newest = max(actions, key=lambda r:(r["submitted_at"],r["id"]),default=None)
    require(newest and newest["state"] == "APPROVED" and newest["commit_id"] == commit,
            "No current independent approval for this commit")

def review(number, commit, reviewer, initiator):
    import json
    def get(route):
        return json.loads(subprocess.check_output(["gh","api","--hostname","github.com",
            "repos/Vellivex/v-security-suite/"+route], text=True))
    require(number > 0, "Invalid PR number")
    route = f"pulls/{number}"
    require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9-]{0,38}",reviewer), "Invalid reviewer")
    # Compare the claimed operator with the current CLI identity.
    login = json.loads(subprocess.check_output(["gh","api","--hostname","github.com","user"],text=True))["login"]
    require(login.lower() == initiator.lower(), "Unexpected operator account")
    def check_current_approval():
        pr = get(route)
        require(get("collaborators/"+reviewer+"/permission")["permission"] in ("write","admin","maintain"),
                "The independent reviewer must be a repository maintainer or writer")
        reviews = get(route+"/reviews?per_page=100")
        require(isinstance(reviews, list) and len(reviews)<100,
                "Review history needs separate pagination checks")
        require_review(pr,reviews,commit,reviewer,initiator)
        return pr

    first = check_current_approval()
    require(get("immutable-releases")["enabled"] is True, "Immutable releases are required")
    # A decision can be dismissed, a PR retargeted or evidence edited without a new commit.
    current = check_current_approval()
    require(first["title"] == current["title"] and first.get("body") == current.get("body")
            and first["user"]["login"] == current["user"]["login"]
            and first["base"].get("sha") == current["base"].get("sha"),
            "The release request changed during review")
    print("Review and repository settings checked for",commit)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    sub=parser.add_subparsers(dest="mode",required=True)
    create=sub.add_parser("init")
    create.add_argument("directory",type=Path)
    inspect=sub.add_parser("verify")
    for name in ("unsigned","signed","tools"):
        inspect.add_argument("--"+name,type=Path,required=True)
    for name in ("unsigned-sha","cert-sha"):
        inspect.add_argument("--"+name,required=True)
    inspect.add_argument("--previous-version",type=int,required=True)
    check=sub.add_parser("review")
    check.add_argument("--pr",type=int,required=True)
    for name in ("commit","reviewer","initiator"):
        check.add_argument("--"+name,required=True)
    args=parser.parse_args()
    if args.mode == "init":
        provision(args.directory)
    elif args.mode == "review":
        review(args.pr,args.commit,args.reviewer,args.initiator)
    else:
        verify_pair(args.unsigned,args.signed,args.unsigned_sha,args.cert_sha,args.previous_version,args.tools)
if __name__ == "__main__":
    try:
        main()
    except (ValueError,OSError,subprocess.CalledProcessError,KeyError,TypeError,zipfile.BadZipFile) as exc:
        sys.exit("Release check stopped: "+(str(exc) if isinstance(exc,ValueError) else type(exc).__name__))
