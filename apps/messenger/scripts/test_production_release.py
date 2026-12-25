# SPDX-License-Identifier: GPL-3.0-or-later
"""Local checks with synthetic metadata only."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import production_release as gate

PIN = 'b' * 64
HEAD = 'a' * 40
GOOD = ("package: name='com.vellivex.messenger' versionCode='56' versionName='0.1.0-rc56'\n")
SIGNED = ("Verified using v2 scheme (APK Signature Scheme v2): true\n"
          "Verified using v3 scheme (APK Signature Scheme v3): true\n"
          "Signer #1 certificate SHA-256 digest: " + PIN + "\n")
REPO = {"full_name":"Vellivex/v-security-suite"}
PR = {"head":{"sha":HEAD,"repo":REPO}, "base":{"ref":"main","repo":REPO},
      "state":"open", "draft":False, "user":{"login":"ExampleAuthor"}}
DECISION = {"user":{"login":"ExampleReviewer","type":"User"},"id":7,
            "commit_id":HEAD,"state":"APPROVED","submitted_at":"2026-01-01T01:00:00Z"}

class ReleaseTest(unittest.TestCase):
    def test_separate_package_only(self):
        gate.require_package(GOOD,55)
        for bad in (GOOD.replace("messenger","messenger.alpha"),GOOD.replace("rc","alpha"),"",
                    GOOD+"application-debuggable",GOOD+"application-testOnly",
                    GOOD+"android.permission.REQUEST_INSTALL_PACKAGES",
                    GOOD+"android.permission.INSTALL_PACKAGES"):
            with self.assertRaises(ValueError):
                gate.require_package(bad,0)

    def test_version_increases(self):
        for prior in (56,57,-1):
            with self.assertRaises(ValueError):
                gate.require_package(GOOD,prior)

    def test_signature_report(self):
        gate.require_signer(SIGNED,PIN)
        for report in (SIGNED.replace(PIN,'d'*64),SIGNED.replace("true","false",1),
                       SIGNED.replace("v3","v1"),SIGNED+"Android Debug",
                       SIGNED+"Signer #2 certificate SHA-256 digest: "+PIN+"\n"):
            with self.assertRaises(ValueError):
                gate.require_signer(report,PIN)
        with self.assertRaises(ValueError):
            gate.require_signer(SIGNED.replace(PIN,gate.ALPHA_CERT),gate.ALPHA_CERT)

    def test_installation_payload_and_source_digest(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            def make(name,content):
                path = base / name
                with zipfile.ZipFile(path,"w") as apk:
                    apk.writestr("AndroidManifest.xml",b"fixture")
                    apk.writestr("classes.dex",content)
                return path
            first,second = make('first.apk',b'expected'),make('second.apk',b'changed')
            with patch("subprocess.check_output") as cli:
                for digest in (PIN,gate.sha(first)):
                    with self.assertRaises(ValueError):
                        gate.verify_pair(first,second,digest,PIN,0,base)
                cli.assert_not_called()
                cli.side_effect=[SIGNED,GOOD]
                gate.verify_pair(first,make('third.apk',b'expected'),gate.sha(first),PIN,0,base)
                self.assertEqual(cli.call_count,2)

    def test_no_repository_or_ci_keys(self):
        with patch.dict("os.environ",{"CI":"true"}), patch("subprocess.run") as cli:
            with self.assertRaises(ValueError):
                gate.provision(Path("/nonexistent"))
            cli.assert_not_called()
        with patch.dict("os.environ",{},clear=True), patch("sys.stdin.isatty",return_value=True), \
             patch("sys.stdout.isatty",return_value=True), patch("subprocess.run") as cli:
            with self.assertRaises(ValueError):
                gate.provision(gate.ROOT / "unwanted")
            cli.assert_not_called()

    def test_other_person_and_current_commit(self):
        gate.require_review(PR,[DECISION],HEAD,"examplereviewer","ExampleOperator")
        for reviewer,initiator in (("ExampleReviewer","EXAMPLEREVIEWER"),("ExampleAuthor","ExampleOperator"),
                                    ("ExampleReviewer",""),("ExampleReviewer"," ")):
            with self.assertRaises(ValueError):
                gate.require_review(PR,[DECISION],HEAD,reviewer,initiator)
        for change in ({"state":"DISMISSED"},{"state":"CHANGES_REQUESTED"},{"commit_id":"b"*40}):
            with self.assertRaises(ValueError):
                gate.require_review(PR,[dict(DECISION,id=8,**change),DECISION],HEAD,"ExampleReviewer","ExampleOperator")
        for changes in ([],[dict(DECISION,user={"login":"ExampleReviewer","type":"Bot"})]):
            with self.assertRaises(ValueError):
                gate.require_review(PR,changes,HEAD,"ExampleReviewer","ExampleOperator")

    def test_reject_forks_drafts_and_closed_reviews(self):
        for pr in (dict(PR,draft=True),dict(PR,state="closed"),dict(PR,head={"sha":HEAD,"repo":{"full_name":"other/repo"}}),
                   dict(PR,base={"ref":"other","repo":REPO})):
            with self.assertRaises(ValueError):
                gate.require_review(pr,[DECISION],HEAD,"ExampleReviewer","ExampleOperator")

    def test_github_permissions_and_settings(self):
        responses=[{"login":"ExampleOperator"},PR,{"permission":"write"},[DECISION],{"enabled":True},PR]
        def run(args):
            with patch("subprocess.check_output",side_effect=list(map(json.dumps,args))):
                gate.review(1,HEAD,"ExampleReviewer","ExampleOperator")
        run(responses)
        for position,value in ((0,{"login":"other"}),(2,{"permission":"read"}),(4,{"enabled":False}),
                               (5,{"head":{"sha":"b"*40}})):
            altered=copy.deepcopy(responses)
            altered[position]=value
            with self.assertRaises(ValueError):
                run(altered)

if __name__ == '__main__':
    unittest.main()
