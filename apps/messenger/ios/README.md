# Vellivex Messenger for iPhone

This development build targets the Android Alpha 61 client. It includes direct chats, version 3 private groups, foreground calls, experimental group calling, My day, Hardened and VGuard. Use disposable accounts with one phone per account. Keep the phones unlocked in the foreground. Do not use private messages, real documents or irreplaceable data during testing.

## What to try first

- Pull down on Chats to check up to four verified contacts at a time. Repeated checks rotate through the list. Automatic checks are optional and run only while the unlocked chat list is visible. They contact the key directory and the sealed mailbox. The unread marks stay on this phone. Maximum Protection disables these checks.
- Try protected typing in a direct chat and a private group. Confirm a saved preference with the app PIN. Check that a protected draft is absent when you leave and return. For the standard composer, copy a test phrase and check clipboard expiry after 30 seconds. Copy something else first and check that Messenger leaves the replacement alone.
- On Calls, try the optional relay check only with an authorised test account. It contacts the existing relay using test audio. A temporary transport preference expires and cannot replace the call's own route checks.
- In VGuard, block a tool and then a destination it shares with another tool. Verify that the affected tools stop before a browser opens. Restore the settings afterwards.

## Compare the two platforms

- In **Hardened → VGuard** run a scan and review settings with Messenger locked. See [the iPhone VGuard guide](VGuard.md) for its limits, signed indicators, locked review and Maximum Protection. Verify the signed account grant first. The app includes no purchase or receipt override.
- In a verified direct chat, compare contact codes in both directions, test the search filters and try a reply, author edit, reaction, pin and forward. Use a second phone to check the results. Reopen the inbox after pinning, marking unread and archiving a chat. A chat background is a small local copy. Test replacing and clearing it.
- Review the coordinates before sharing a location. Test manual entry with GPS permission refused, a one-time fix and a timed location. The app has no continuous location sharing. Use synthetic coordinates in cross-platform tests.
- Choose a UTF-8 document or PDF, review its original content and send it with and without a timer. Only the name is replaced. A document can still include location, metadata or hidden content. The iPhone renders PDF pages with Core Graphics in the app. Check the file list after an expiry and verify that no view-once file appears. Use synthetic files only.
- Under **Settings → Chat backups**, choose verified direct chats and write down the generated code separately. Choose up to 16 verified chats, with at most 512 permanent plain text messages in each and 16 MB of text in total. The export rechecks each conversation before saving. Replace an original with an edit and confirm the latest text appears. Check an Android backup from the same account. Imported history up to 32 MiB is read-only and attachments stay closed. A backup cannot restore account keys or live sessions. Copies saved to Files are outside the app and survive account deletion.
- Open **Settings → Linked devices** on a disposable test account. Check the current device is protected and cancel a removal. Verify changed-device handling and a failed challenge with synthetic service data. Never send a removal request for a production device during these checks.
- Test a private note, calendar, shared plan, local memory, business record and game challenge. World Alerts is an optional foreground reader for selected public feeds. These feeds and signed list updates make external requests only when chosen. Neither replaces official emergency notices.
- Calls can show a foreground alert. Test quiet, haptic and audible choices. Check that requiring a relay prevents a direct connection and that Maximum Protection rejects unsuitable routes. Keep real calls within your existing allowance.

## Additional tests on this revision

- In **Calls**, create a short link on a verified chat. Paste it on the other phone. Confirm the link only selects an existing chat. It cannot add a contact, grant access or start the microphone. Reject expired links. Enable recent calls, finish a connected call and confirm the shortcut disappears after locking. Check the saved reduce-data choice on video and voice separately.
- Check **Hardened → Privacy dashboard** against App Lock, the selected route and the signed access status. Open **VVault** with a fictional passphrase and compare a protected package on Android. Inspect it with **VRelay** without typing the passphrase. Keep a copy of the original synthetic test text outside the app for comparison.
- The **Online tools** list has seven reviewed destinations. Each one opens on request using a temporary website profile. The service sees the connection, and VMail may use a Cloudflare check. VNumber is public. Never enter private codes there. Tool sign-in is separate, with optional Messenger approval when a matching sign-in request is available. Leaving closes the embedded session. Test with a disposable account, confirm the correct site and check closing, locking, capture and expiry. Web calls have separate microphone approval and do not apply Messenger effects. No automated test uses a live tool account.
- In a regular direct conversation, test leaving and reopening an unsent text. Lock and confirm the draft clears. Try a reviewed copy to separate synthetic recipients, compare the expiry limits, and test a partial failure without replaying a successful send.
- Test My day with local records, two-player challenges and the opt-in reminder on a physical test device. Review only fictional financial data in an exported PDF. The exported copy is outside Messenger. No payment processor is involved.
- When a screen capture is reported after a screenshot, app relocking can protect subsequent screens only. It cannot remove the screenshot already taken.

## Build on a Mac

Use Xcode 26 with an installed iPhone Simulator runtime, command-line tools, Python 3, Node.js 22.2 or newer and Git. The full test suite also uses Java 21 and Go 1.24 or newer. Go builds a disposable relay restricted to the local machine. It is excluded from the app. From the repository root run the following commands.

```sh
python3 apps/messenger/ios/Scripts/prepare.py
open apps/messenger/ios/build/Vellivex.xcodeproj
```

Preparation verifies the pinned archives, extracts the local Swift packages, builds the shared media resource and generates the project. Keep changes in the source files and project.yml. Both launchers use the same blue mark on a solid black background. The iPhone icon is generated from the Android launcher vector. The generated directory is temporary. A digest mismatch stops preparation. Review the upstream release before changing any expected digest.

Choose the Vellivex scheme and a simulator in Xcode.

## Free personal iPhone build

On a Mac with Xcode 26, Python 3 and Node.js 22.2 or later, run the following from the repository root. You can run this directly without the simulator preparation step.

```sh
python3 -B apps/messenger/ios/Scripts/test_personal.py
python3 -B apps/messenger/ios/Scripts/personal.py
open apps/messenger/ios/build/VellivexPersonal.xcodeproj
```

The script prepares the pinned inputs, generates a separate project and builds the app and keyboard for a generic arm64 iPhone. It checks both identifiers, the keyboard’s restricted permissions, the app icon and the exact bundled resources. It never pairs a device, signs an app, asks for credentials or changes the standard bundle identifiers. Use `--prepared` only if you already ran `Scripts/prepare.py` on this revision. Keep `.local-signing/personal-id` on the Mac so rebuilding uses the same randomly generated identifiers. The generated project and local ID are excluded from version control.

1. [Pair an unlocked iPhone with Xcode](https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices) using a cable. Use an iPhone running iOS 17 or later that your installed Xcode version supports. Follow the phone’s prompts to trust the Mac and [enable Developer Mode](https://developer.apple.com/documentation/xcode/enabling-developer-mode-on-a-device).
2. Sign in only in Xcode under Settings → Apple Accounts. In the project editor, select each of **Vellivex** and **VellivexKeyboard** under Targets. Under Signing & Capabilities, keep automatic signing enabled and choose the same **Personal Team** for both. Keep the generated identifiers. You may need to choose the team again after regenerating the project.
3. Select the **Vellivex** scheme and the paired iPhone, then choose Product → Run. Apple handles signing on the Mac. Repeat for a second test phone if needed. Keep credentials, signing data, personal identifiers and build logs off chat and out of source control.
4. [Apple’s Personal Team limits](https://developer.apple.com/help/account/basics/about-your-developer-account) include three registered devices, three installed apps per device and ten App IDs. The provisioning profiles expire after seven days. Rebuild and reinstall through Xcode with the same team and identifiers. This is a local development install with no distribution or background ringing.

## Automated checks

Run `bash apps/messenger/ios/Scripts/ci.sh` on the macOS test runner. It needs JDK 21, Python with a working virtual environment, Node.js and Chrome. The fixture runs a separate local Synapse instance, an Android Kotlin/JVM message peer and a browser media peer. Run `python3 -B apps/messenger/ios/Scripts/verify_android.py` to check pinned Android Alpha 61 inputs and extracted protocol functions. The test setup runs this check automatically. The Android comparison covers these protocol paths. It does not run a complete Android phone. The test suite creates disposable keys and uses generated tones and pictures. Simulator tests are separate from tests of physical phones. Do not copy the build directory or simulator data into a release.

## Two-phone checks

1. Open the test build on an iPhone and the current compatible Android test build on another phone. Sign in with distinct test accounts. Keep recovery keys off the other phone. Never place codes, tokens, keys or message bodies in a bug report.
2. Start with an exact username or fresh contact link. Check the displayed ID before confirming. Accept the invitation on the second phone. Open the chat on both, compare contact codes in person and confirm on each. Check that a revoked link no longer finds the contact.
3. Send different messages both ways. Repeat after closing and reopening each app. Test an expiring message, a pending send while offline and reconnection. Send ordinary and disappearing photos, voice notes and clips both ways. Check expiry during download and paused playback. A shorter shared timer takes priority. Check that there are no duplicate messages or silent changes of delivery method.
4. Turn off shared and personal timers and send a view-once photo and video in both directions. Check that dismissing the prompt before opening preserves the view, and that leaving the open photo or finishing the video consumes it. Try reopening after a restart. The server must approve the single use. If interrupted after approval, a view may be lost. The sender can retain the original.
5. Call from each phone in turn. Check the earpiece, speaker, mute, hang-up and call timer. Repeat with video, front and rear cameras, full screen and a camera-free answer. Disconnect an active headset and check that the call ends without routing private audio to the speaker. Check the received picture and voice on the other phone. A route choice or preview by itself must never start a call.
6. On a test account already entitled to Hardened, preview a voice effect and masked media. Check the received version, change effects mid-call, lock the phone and test capture protection. Enable Hold to read and check that direct and group text disappears on release. Set a decoy PIN and enter it after locking. Relock, use the normal PIN and check the original inbox is intact. Check the offline keyboard and Vault with synthetic content. Never test emergency deletion on a real account.
7. Check a declined permission, a rejected invitation, an offline contact and a lost connection. Record only the build IDs, OS versions, direction, route, pass or failure, and a short description without account details.

## Scheduled texts and media settings

Schedule ordinary text from an established, verified direct chat. Set a near-future time and confirm the contact and expiry timer. Edit one draft and cancel a second one. Keep the first conversation open and unlocked until the send. Check both phones for a single copy. Repeat while offline or away from the conversation. By default the verified chat must remain open. An individual schedule can also allow an attempt from other screens while Messenger stays open and unlocked. There is no scheduled background delivery. A changed identity or timer holds the message. Check an uncertain delivery with the other tester before choosing to send a new message.

Choose separate settings for voice calls, video calls, voice notes and recorded videos under **Voice and camera**. Restart and check the choices for the same account. Old recording preferences shared across accounts require a fresh choice. Review every effect on both phones. If you intentionally select natural audio, check that the next protected recording still uses the saved preference.

For a moving mask in the studio, select a short clip, choose **Areas** and **Add moving area**. Draw an area on the first and last selected frames and review the entire exported clip. The area follows a straight line and holds each endpoint outside the interval. It does not track a subject automatically. Test changes of direction and use fixed areas for anything else that must stay covered.

## App Lock on a physical iPhone

Biometric unlock starts off. Set a Messenger PIN first. From App Lock, confirm that PIN and explicitly approve Face ID or Touch ID. Only use this on a phone where everyone enrolled should be allowed to open the real inbox. The app still needs the Messenger PIN for App Lock changes.

Try cancellation, an unsuccessful match, switching away during the prompt and a successful unlock. Check that a capture or interruption leaves the inbox hidden. Test a PIN change and verify biometric unlock turns off. The automated state tests use simulated biometric responses. Only an enrolled physical iPhone can verify the sensor and Keychain prompt.

## Three-phone checks

1. Use three test accounts across both platforms. Establish a direct chat and confirm the contact code in person for each pair. Keep the private groups view open to exchange pending copies.
2. Create a new group and invite the other two contacts. Check that both must accept. Check all three membership lists, then send messages, replies, reactions and a timed attachment from each phone. Take one phone offline and verify delivery after reconnecting. Test a protected attachment queued across a restart.
3. Make one participant read-only, then remove them. Check they cannot send or read later posts. Invite them again and verify they must accept a fresh invitation. Confirm that blocking a member pauses delivery.
4. With the existing test service available and within its calling allowance, try a short group voice call and a group video call in each direction. Confirm the participant list, the received audio and video, local mute, permission denial and departure. Verify a membership change or a phone lock ends the affected session. Use short synthetic examples to conserve relay capacity.
5. Record results separately for each direction. Automated group checks cover message delivery, call invitations, the conference page and protected key exchange. They do not establish live multi-phone media quality or capacity.

## Limits

Open Messenger to review calls and chat invitations. Background ringing is unavailable in this development build. Private groups need current clients and verified direct contacts. Older version 2 groups are unsupported. Group media does not include view-once or offline QR messages. Group calling still needs end-to-end physical testing. Manual video masks support one moving area and up to seven additional fixed areas. Contact keys and the signed log are checked locally. There is no claim of independent auditing. Screenshots and external cameras can still capture content. Server-dependent account actions require the matching service capability.
