# Messenger security acceptance for the next Android test build and iPhone development build

Use synthetic accounts and a non-production service for these checks. Keep real secrets, logs and contact data off issue trackers. See [the release requirements](security-acceptance.md) and [the separate log monitor](monitor.md).

## On each supported phone

Record the public build revision, model family, OS and security patch date, the exact result and whether the run used a simulator or real hardware. Record any skipped check. Stop distribution if the signer changes, test entitlements appear, a downgrade is offered, keys change silently, an old session can resume after revocation or media is exposed before trust is established.

1. Install over a test profile on stock Android and again on a supported GrapheneOS Pixel without Play services. Keep the bootloader locked. Use a separate non-owner profile as a second check. Compare the signed APK, package ID and existing signer. A request to uninstall is a failure. Verify local history survives an update, a restart and a reboot.
2. In the alpha update UI, check for a release. The automatic check remains optional. A future locked binary must retain the same version, byte count and digest on later checks. A lower offer or changed file must fail. Confirm the installed-file match only when the app has a matching receipt. The check stores one public version, size and digest locally. Resetting app data removes this history. Two matching hosted builds share a provider and require an independent rebuild for external assurance.
3. On Android, grant optional sharing to test contacts in direct and group conversations. Reset sharing from Recovery and safety. Reopen after a reboot and confirm all optional signals remain off while unrelated controls survive. Check any other signed-in phones separately. iPhone has no corresponding optional receipt grants.
4. On an isolated test phone with Hardened access, enable VGuard Watch and confirm a test app update with sensitive privileges triggers a review. Check the screen-lock warning on a disposable device with no real data. Leave VGuard, return, and confirm prior observations are gone. Watch samples visible changes while open. It cannot rule out spyware.
5. On an iPhone development build and the Android build, compare contact codes over a separate channel. Repeat direct messages, media and foreground calls both ways on Wi-Fi and mobile data. Replace a test identity. Check that strict verification prevents sending or opening new protected media until verified again. Repeat with a blocked relay. Reject automatic direct fallback. Confirm Maximum mode blocks unsupported actions. Test interruption, denied camera access, a revoked relay grant, app locking, a route change and a cold start on each phone.
6. Check profiles, changed membership, 100-member test groups and 20-way calls wherever the feature is available. Mark unavailable features explicitly. A passing Android test does not establish iPhone support.
7. Compare a public snapshot against an independently obtained, authenticated witness receipt on an external operator's machine. Repeat with a mismatched and stale sample. Failure must preserve the last accepted state. Keep enforcement disabled on existing users until there is an independent, reachable witness and deployment testing has succeeded.

## Required evidence before a production claim

Attach the actual signer check, build hashes, independent reviewer decision, independent audit scope and dated device observations. Record the deployed server configuration separately. The existence of this checklist, automated review, emulator results and test signatures cannot substitute for that evidence.
