# Messenger release security

## Current decision

Keep production on hold. These checks can run without publishing a file, authorising a new operator or changing the service. Require a separate review of each release candidate. Public test results are evidence for a review. A test pass cannot authorise publication.

## Verify the software

1. Record the reviewed commit and source tree. Require the public identity check and the complete security and iPhone workflows to pass on that commit. Confirm the Android production candidate has the intended service origin, application ID, version and permissions. The two clean builds must produce the same unsigned APK digest. Both jobs run on one provider. Repeat the build on an independently administered machine using the pinned inputs before claiming independent reproduction.
2. Test with disposable accounts on a supported stock Android phone, a current GrapheneOS phone and an iPhone. Follow the [Android acceptance checks](release-acceptance.md) and [iPhone two-phone checks](../ios/README.md). Record only build identifiers, OS versions, outcomes and redacted diagnostics. Never save message bodies, contact codes or private keys in CI.
3. Confirm both directions of direct messaging, queued sends and retries, attachments, call audio and video, declined permissions, simulated network loss, backgrounding and relock. Check that changed contact keys pause delivery until the new codes have been compared. Check the Android strict setting, the manual comparison and the Matrix verification paths separately. A saved account comparison cannot stand in for verification of every device.
4. On the GrapheneOS phone check the key protection actually reported by Android. Use the built-in Auditor with an independently trusted second device and repeat an existing pairing. A shortcut, a fresh pairing, a simulator or a local scan cannot certify a clean device. Test hardware key access after a restart and biometric re-enrolment. Confirm recovery remains possible.
5. Confirm the iPhone signed build uses the intended team, entitlements, privacy usage strings and provisioning profile. Test Keychain access when locked and after reboot, denied access, app switcher protection and the keyboard without Full Access. Confirm iPhone limitations in the platform README before describing supported features.

## Release approval

Make a non-draft in-repository pull request into main with "Production release" in its title. Include the reviewed tree, both build digests, phone test evidence, signer fingerprint and deployment scope. Use only public-safe summaries. Have an authorised maintainer other than the author and operator approve the exact commit. An automated chat review is advisory. Never grant it the signing key.

Run the following on the review machine using a trusted copy of the script and the operator's authenticated GitHub CLI. Use Python 3.11 or newer. The script checks the production release title, open PR, commit, account, reviewer permission and current decision. It checks the release lock and then reads the PR, permission and decisions again. A changed description, title, author or target revision stops the check even if the app commit is unchanged. Review the scope and evidence yourself. These reads cannot prevent changes after the check. Hold if any check fails and repeat immediately before signing. Enforce the same separation through the repository's protected release process before going live.

```sh
python3 -B apps/messenger/scripts/production_release.py review \
  --pr "$PR_NUMBER" --commit "$COMMIT" --reviewer "$REVIEWER" --initiator "$OPERATOR"
```

## Android signing and migration

The production candidate uses com.vellivex.messenger and a separate identity. It installs alongside the alpha. It cannot silently import private storage or replace the existing alpha. It defaults to requiring verified contacts and does not use the alpha download channel. Confirm recovery and access on the new installation with a test account before retiring an old installation. Do not erase a working installation or promise history transfer.

Generate the long-lived key only on the owner's trusted offline workstation, with a private parent directory outside the repository. Use a unique strong password, keep the key and password separately, make an encrypted offline backup and test its restoration on an isolated machine. Record the public certificate digest through a separately trusted channel. The init command creates a new directory, prompts through keytool and prints the public digest. It never uploads a key.

```sh
python3 -B apps/messenger/scripts/production_release.py init "$NEW_PRIVATE_DIRECTORY"
```

Use the Android build tools to sign the approved unsigned APK offline with that key, v2 and v3 enabled and v1 and v4 disabled. Do not use the alpha or test key. Verify the signer, increase in version number, unsigned digest and content of every signed payload entry. Use the independently recorded digests. Set the previous version to zero only for the first production release.

```sh
python3 -B apps/messenger/scripts/production_release.py verify \
  --unsigned "$UNSIGNED_APK" --signed "$SIGNED_APK" --tools "$BUILD_TOOLS" \
  --unsigned-sha "$APPROVED_UNSIGNED_SHA256" --cert-sha "$APPROVED_CERT_SHA256" \
  --previous-version "$LAST_PUBLISHED_VERSION_CODE"
```

Verify the signed APK on a separate device and record its SHA-256 before distribution. Publish only after a final independent release decision. Verify immutability and the actual downloaded digest before announcing availability. Never publish a CI test signature. For a correction issue a new signed version with a higher version number.

## Key history and service changes

The test builds authenticate the operator. No independent witness is enrolled. Follow the [monitor procedure](monitor.md) to verify separate operators. Authenticate the witness organisation and public key independently. Confirm the service delivers fresh cosigned checkpoints for all supported accounts, including publication and withdrawal. Test missing entries, a changed key, expired receipts, lost connectivity and recovery with synthetic accounts. Only then pin the same public witness on both platforms in RELEASE_WITNESS_PIN and VxLog.releaseWitnessPin and repeat the acceptance checks. A key selected by the messaging server cannot supply independence.

Review [deployment settings](../server/deploy/README.md) separately. No setting here changes a live server. Verify encrypted backups and restoration, check that calls are idle and agree a maintenance window before a service change. Preserve trial limits, account controls and existing state. Check rate limits, contact links, revocation, recovery and the sealed delivery socket after a staged change. Stop on missing or inconsistent evidence.
