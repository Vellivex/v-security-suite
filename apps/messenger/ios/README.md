# Vellivex Messenger for iPhone

This source build tests one-to-one messaging, foreground calls and Hardened tools. This build supports view-once photos and videos. This separate test branch also includes version 3 private groups and experimental group calls. Use two disposable accounts with one phone per account. Keep the phones unlocked in the foreground. Do not use private messages, real documents or irreplaceable data during testing.

## Maximum Protection

See [VGuard for iPhone](VGuard.md) for local checks and PIN setup. Maximum Protection permits only text in existing chats with previously compared contacts. Hold a message to read it and release to hide it. Maximum Protection keeps **Hold to read** on without changing your saved choice. Calls, attachments and message search stay unavailable while it is on. Loss of signed access or a valid connection check pauses chats. The normal Messenger PIN still lets you return to standard settings after access expires.

Use a physical iPhone to check Secure Enclave operation, screen recording, route changes and the lock screen. The simulator cannot establish these protections on a real device.

## Build on a Mac

Use Xcode 26 with an installed iPhone Simulator runtime, command-line tools, Python 3, Node.js 22.2 or newer and Git. From the repository root run the following commands.

```sh
python3 apps/messenger/ios/Scripts/prepare.py
open apps/messenger/ios/build/Vellivex.xcodeproj
```

Preparation verifies the pinned archives, extracts the local Swift packages, builds the shared media resource and generates the project. Keep changes in the source files and project.yml. Both launchers use the same blue mark on a solid black background. The iPhone icon is generated from the Android launcher vector. The generated directory is temporary. A digest mismatch stops preparation. Review the upstream release before changing any expected digest.

Choose the Vellivex scheme and a simulator in Xcode.

## Personal iPhone testing

Run these commands on a Mac to prepare a separate development project for a connected iPhone.

```sh
python3 -B apps/messenger/ios/Scripts/test_personal.py
python3 -B apps/messenger/ios/Scripts/personal.py
open apps/messenger/ios/build/VellivexPersonal.xcodeproj
```

The script prepares pinned inputs and checks an unsigned arm64 build. It verifies both bundle identifiers, the offline keyboard, permission disclosures and the packaged VGuard list. The generated identifier stays in the ignored `.local-signing/` folder so later builds can reuse it. Keep this folder and build logs private.

Pair the test phone with Xcode. Sign in locally under **Settings → Apple Accounts**. In the project editor select the same Personal Team for **Vellivex** and **VellivexKeyboard** under **Signing & Capabilities**. Choose the Vellivex scheme and paired phone, then **Product → Run**. Signing and installation happen in Xcode. See [Apple’s account guidance](https://developer.apple.com/help/account/basics/about-your-developer-account) for provisioning limits. This procedure supports local testing only.

## Automated checks

Run `bash apps/messenger/ios/Scripts/ci.sh` on the macOS test runner. It needs JDK 21, Python with a working virtual environment, Node.js and Chrome. The fixture runs a separate local Synapse instance, an Android Kotlin/JVM message peer and a browser media peer. The test suite creates disposable keys and uses generated tones and pictures. Simulator tests are separate from tests of physical phones. Do not copy the build directory or simulator data into a release.

## Contact and device protections

This iPhone build requires an explicit comparison before personal messages, files, mail collection, delivery retries and calls. Invitation and encrypted setup traffic still reaches the service. Tap **Compare contact codes** and check every character with the other person, in person or over a separate trusted channel. Never confirm a mismatch. The app checks the signed device directory and refreshes the operator's log when saving. This default alpha accepts an absent entry with manual comparison. It has no independent witness.

A separate reviewed build can enforce C2SP checkpoint cosignatures. The operator key stays pinned. Provision the separately authenticated witness's public vkey in `VxLog.releaseWitnessPin` at build time after confirming its identity and independence. A configured build requires both accounts to have matching entries and a checkpoint signed by the operator and the witness. It rejects receipts older than 24 hours or more than 5 minutes in the future. Historical checkpoints can predate witness enrolment. The log service cannot supply or change this trust setting. The built-in tests use temporary synthetic signers only. No live witness has been provisioned.

The account record uses the iPhone Keychain with device-only access while unlocked. Messenger checks the access class when it reads the record. A phone passcode is important. This setting cannot protect content on a compromised or unlocked device. The release build disables Xcode testability.

## Two-phone checks

1. Open the test build on an iPhone and the current compatible Android test build on another phone. Sign in with distinct test accounts. Keep recovery keys off the other phone. Never place codes, tokens, keys or message bodies in a bug report.
2. Start with an exact username or fresh contact link. Check the displayed ID before confirming. Accept the invitation on the second phone. Open the chat on both phones. On iPhone confirm that the composer and calls stay unavailable before comparison. Compare contact codes in person and confirm on each. Close both apps, reopen and check the saved comparison on the same device and room. Check that a revoked link no longer finds the contact.
3. Send different messages both ways. Repeat after closing and reopening each app. Test an expiring message, a pending send while offline and reconnection. Send ordinary and disappearing photos, voice notes and clips both ways. Check expiry during download and paused playback. A shorter shared timer takes priority. Check that there are no duplicate messages or silent changes of delivery method.
4. Turn off shared and personal timers and send a view-once photo and video in both directions. Check that dismissing the prompt before opening preserves the view, and that leaving the open photo or finishing the video consumes it. Try reopening after a restart. The server must approve the single use. If interrupted after approval, a view may be lost. The sender can retain the original.
5. Call from each phone in turn. Check the earpiece, speaker, mute, hang-up and call timer. Repeat with video, front and rear cameras, full screen and a camera-free answer. Check the received picture and voice on the other phone. A route choice or preview by itself must never start a call.
6. On a test account already entitled to Hardened, preview a voice effect and masked media. Check the received version, change effects mid-call, lock the phone and test capture protection. Check the offline keyboard and Vault with synthetic content. Never test emergency deletion on a real account.
7. Check a declined permission, a rejected invitation, an offline contact and a lost connection. Record only the build IDs, OS versions, direction, route, pass or failure, and a short description without account details.

## Three-phone checks for the group test branch

1. Use three disposable accounts with compatible Android and iPhone test builds. Compare the contact code for every pair before testing a group. Check that an unconfirmed contact cannot join the call or receive a group copy.
2. Invite the other phones, accept on each and compare the participant lists. Test a message, reply, reaction and expiring file in each direction. Disconnect a phone, send a copy, then reconnect it. Check a removed member needs a fresh invitation. Verify that blocking a member pauses delivery.
3. Turn on **Hold to read**. Check group text stays concealed until pressed. End the call, return to the chat list and enable **Maximum Protection**. The groups entry should disappear. Group delivery, group media and conferences remain unavailable in this mode. The shared direct mailbox can retain encrypted pending group data until standard mode resumes.
4. Use only existing no-cost test capacity for physical conference checks. Confirm the participants, camera, microphone, media effects, permission denial and departure. Check that locking the phone or changing membership stops the relevant session. Record results without personal identifiers or content.

The automated checks use synthetic fixtures and an offline conference page. A passing run does not establish live multi-phone media quality. Keep this branch separate from release builds until those checks are complete.

## Limits

Calls and chat invitations are reviewed inside the open app. This build does not promise background ringing. Version 3 groups require compatible clients and compared direct contacts. Group view-once media and offline QR packages are unavailable. Real group calls still need physical testing. Contact keys and the signed log are checked locally. There is no claim of independent auditing. Screenshots and external cameras can still capture content. Server-dependent account actions require the matching service capability.
