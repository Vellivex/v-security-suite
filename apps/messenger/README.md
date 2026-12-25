# Vellivex Messenger Android alpha

**Alpha 59 keeps Messenger locked while you review multiple Android settings.** [Continue through the checklist](docs/alpha59-android.md) without entering the PIN for each page.

**Alpha 58 adds optional Maximum Protection for Hardened.** [Set up verified direct messaging](docs/alpha58-android.md), review other linked devices and manage the separate app firewall.

**Alpha 57 adds a foreground watch, signed indicator updates and offline domain checks.** See [VGuard in Messenger Hardened](docs/alpha57-android.md) for key protection, changes in access, coverage limits and optional update privacy.

**Alpha 56 adds on-device VGuard checks to Hardened.** [Check one Android profile and the active network](docs/alpha56-android.md), review possible stalkerware indicators and open the optional app firewall. No scan can guarantee that a phone is free of spyware.

**Alpha 55 adds contact review, one-call relay controls and screen protection.** See the [Android test guide](docs/alpha55-android.md) for a two-phone walkthrough and limits on recording, alerts and clipboard cleanup.

**Alpha 54 adds call setup and improves Start fresh recovery.** The [Android test guide](docs/alpha54-android.md) explains private previews, protected media and the server-controlled same-email pilot.

**Alpha 53 introduces Vellivex Life.** See the [Android test guide](docs/alpha53-android.md) for the organiser, games, business tools, optional source checks and known limits.

**Alpha 46 starts encryption automatically.** Use one signed-in phone per account and update all test phones. See the [Android test guide](docs/alpha46-android.md) for setup, the waiting queue, call protection and current limits.

Messenger is an Android source alpha for one-to-one and private group text conversations. The core is free. Use fictional conversations when testing the app or the local server described below.

Sign in by email, share a Vellivex ID by QR code or Matrix link, and accept the chat invitation. The app remembers the first keys it sees. Compare security codes through a separate trusted channel to check who owns them. Investigate a change before continuing.

See the [Alpha 42 Android guide](docs/alpha42-android.md) for relay route recovery, incoming attachment timers, opening a restored search result in a verified chat and checking contact keys.

See the [Alpha 41 Android guide](docs/alpha41-android.md) for older-message search, checking a phone transfer and opening a timed PDF.

See the [Alpha 40 Android guide](docs/alpha40-android.md) for stalled calls, after-reading timers, group invitations and background reconnection.

See the [Alpha 39 Android guide](docs/alpha39-android.md) to test relay audio, check background delivery and hide notification details in one chat.

See the [Alpha 38 Android guide](docs/alpha38-android.md) for the optional one-time local text viewer and its limits.

See the [Alpha 37 Android guide](docs/alpha37-android.md) for usernames, revocable invitations and host-approved call groups.

See the [Alpha 36 Android guide](docs/alpha36-android.md) for relay-only testing, recent message search, media, moving a history backup and checking for updates.

See the [Alpha 35 Android guide](docs/alpha35-android.md) to test answering on Wi-Fi, background recovery, quiet hours and optional notification replies.

Use the [Alpha 34 Android guide](docs/alpha34-android.md) to try the original blue theme, chat selection, swipe replies, session drafts and call setup recovery.

Use the [Alpha 33 Android guide](docs/alpha33-android.md) to check the redesigned inbox, conversation, calls and profile, timed mutes and two-phone calling.

Use the [Alpha 32 Android guide](docs/alpha32-android.md) to test one-way audio recovery, custom folder rules, rescheduling pending texts and gallery previews.

See the [Alpha 31 Android checks](docs/alpha31-android.md) for call recovery and camera-free answers, invitations, private contact notes, checking backups and editing photos.

See the [Alpha 29 Android guide](docs/alpha29-android.md) to choose whether answering needs the Messenger PIN and check calls during screen-off.

See [disappearing media in Alpha 26](docs/alpha26-android.md) and the [Alpha 25 guide](docs/alpha25-android.md) for Standard features, limitations and phone checks. The production website can still offer an earlier version.

See the [Alpha 28 Android guide](docs/alpha28-android.md) for transferring restored files, linked deletion requests, timed documents, group receipts and camera controls. Create new group invitation links after upgrading.

See the [Alpha 27 Android checks](docs/alpha27-android.md) for notification controls, locked calls, backup combination and contact comparisons.

## Everyday messages and media

Use the magnifying glass in **Messages** to find a conversation by name or Vellivex ID. Open **Conversation options → Pin conversation** to keep it at the top of your inbox. Pins are stored in your own Matrix account data. You can accept or decline direct and group invitations.

**Conversation options → Chat privacy** controls read receipts and typing indicators for this chat on this device. Both start off. When you enable an indicator, other chat members and the homeserver can see the activity you share while the chat is open.

The message menu includes **Reply**, **React**, **Edit** for your own delivered text, and **Forward** to another verified conversation. Forwarded attachments are re-encrypted for the destination. Open **Conversation options → Search conversation** to find a sender, filename or text. Choose **Search earlier messages** to load more of the conversation.

Set **Default timer for my texts** in a conversation to apply a timer to future outgoing texts and replies from this device. Use **Timer for next text** for a one-message override, including sending an untimed text where the shared timer permits it. The conversation creator can set a **Shared message timer**. The shorter applicable duration wins on updated clients. Choose a preset or a custom interval from one second to four weeks. The timer starts when the server receives it. Updated Messenger clients hide expired text even after reopening the conversation. Search and notification previews omit timed text. Earlier clients see a generic placeholder. Encrypted history, backups and a recipient’s saved copies can remain.

**Shared limits on attachments in this source build.** Existing shared text timers also limit new attachments sent by this build in verified chats and groups. Each copy gets the shorter of the selected duration and the shared limits checked for that destination before and after upload. The clock starts at the server event time. Updated clients hide the file and caption together. A shorter incoming rule on one phone can hide its own copy first. Personal incoming, reading and opening preferences stay local.

Choose a supported photo, video, audio clip or privately previewed document. If a timer starts during a document upload, review the document again. With a shared limit, send files as new attachments. Forwarded files, profile-photo updates, view-once media and unsupported documents cannot use the timed format. A failed check stops that copy. Earlier copies in a batch can already have arrived.

Update each sender before relying on this behaviour. Older clients can still send permanent files and saved copies can survive. This change does not erase encrypted server history, old copies or third-party captures. Polls, location shares, V Cipher packages and calls have separate behaviour. A setting change and message delivery are separate operations. A change after the final check may only apply to later sends. Devices with different clocks can hide a copy at different moments.

Open **Attach → Search built-in GIFs** for ten searchable animations that work without an external GIF service. **GIF** still lets you pick a file from the phone. With an updated homeserver, Messenger accepts attachments up to 12 MiB and videos up to five minutes within that size. Previous pilot servers retain their existing 5 MiB limit.

Choose **View once** on the review screen for a photo or video. For up to 30 days, a recipient can open it once across devices on the same account. Sending and opening require a connected, updated homeserver. It records an opaque claim before Messenger reveals the item. If the winning device is interrupted at that point, the opening can be lost. Leaving the viewer or backgrounding Messenger ends the viewing session. Older clients get a text placeholder. A supported server backup restore invalidates earlier items. Recipients can still photograph the screen, and modified clients with the encryption keys may retain a copy.

Use **Share current location** to preview a single location and confirm which conversation receives it. The recipient can choose whether to open those coordinates in a map app.

## Private group chats

Start a new conversation, choose **New group**, enter a name and select 2–99 contacts with current keys. Standard groups support 100 people in total, including the creator. Pending invitations reserve a place until the person declines or the invitation is withdrawn. Open the member list to see who has joined and how many places are used. The creator can invite more verified contacts from the same service. Groups above 32 people need an updated Messenger app for every participant and a homeserver configured for larger groups.

Group messages use automatic hybrid sessions inside Matrix end-to-end encryption. Each joined member needs a compatible phone before receiving new content keys. Open a direct conversation to check identity changes. New group names, descriptions and member labels travel inside encrypted messages. A generic title is shown until the creator syncs with verified members. The service can still see membership, earlier public labels and metadata, and references to the encrypted details. New members receive messages sent after joining.

In a group with current keys, choose **New poll** to ask a question and add answers. Group members can vote and see who selected each option. The poll creator can close voting.

## Voice and video calls

Open a direct chat with encryption ready and tap **Voice call** or **Video call**. The other person sees **Answer** and **Decline** even when they are in their inbox or another conversation. Android asks for microphone access the first time they answer a voice call, and for camera access when answering a video call.

To receive a call while Messenger is in the background, enable **Your profile → Enable background alerts** and allow Android notifications. With App Lock on, **Answer** requires your usual unlock unless you opt into answering direct calls without the app PIN. Android’s own device lock still applies. You can decline from the call notification.

For a first test, connect both phones to the same Wi-Fi network. On different networks, each person can opt in to **Help connect across networks**. This allows Cloudflare STUN discovery and, when the Messenger homeserver supplies short-lived credentials, a Vellivex TURN relay for encrypted media. Each participant controls their own setting. Networks that block direct connections need a working relay.

An established one-to-one call can continue carrying audio when you press Home or lock the phone. The ongoing call notification can end the call. For video, Messenger releases the camera when you leave the call screen. Return to Messenger, unlock if prompted and tap **Camera on** to start sharing video again.

Three-person voice and video calls are available on a server with group calls enabled. Create a private group containing exactly three joined and verified accounts. Start a group voice or video call from the conversation. A receiving phone can open the group call from its incoming notification. With App Lock enabled, unlock Messenger and confirm you want to join. Keep the group conversation open during the call. Each phone can independently choose whether to use network discovery.

On a server configured for larger conferences, the room creator can choose **Enable group calls** in an existing private group. Start with **Group voice call** or **Group video call**. Other members can open the chat and choose **Join with voice** or **Join with video**. The limit is 20 people in the call, including the starter. A chat can contain 100 people and only those who join the call take a place. Leaving frees a place for another member. The join screen names the conference server that will see the phone's IP address. The private test setup is described in [Local MatrixRTC conference](pilots/conference/README.md).

## App Lock

Open **Your profile → App Lock** to choose a separate six-digit Messenger PIN for this phone. Once enabled, Messenger asks you to unlock when returning to the app, including from an invitation or a notification. If you have enrolled a strong biometric on the phone, you can enable it as a shortcut. Changing the PIN or turning off App Lock requires the current PIN. Your email code and account recovery key cannot reset the local PIN.

App Lock protects access to the app on an unlocked phone. The background service can still receive messages and post the generic alert if you have enabled background alerts.

Signed-in Standard users can permanently delete their own account from their profile. Deletion requires an internet connection, a fresh account email code and explicit confirmation.

### Emergency deletion

Hardened accounts with a current paid or complimentary entitlement can set up an optional emergency PIN. The ordinary App Lock PIN is free. To set it up, sign in, confirm account recovery and open **Your profile → App Lock → Emergency deletion**. Use your ordinary Messenger PIN, the fresh verification code sent to your account email and a different six-digit emergency PIN. Setup requires a connection to a homeserver that supports erasure. Keep the emergency PIN private. Entering it on the Messenger lock screen starts permanent deletion immediately.

The app clears its local chats, session and keys even while offline. It keeps a protected request that can only close the enrolled account. Android retries delivery when a connection is available. Keep Messenger installed until it confirms account closure. If you force-stop Messenger, reopen it to resume. Uninstalling or clearing app storage before delivery discards the request.

After the server confirms deactivation, Android asks you to confirm uninstall the next time Messenger is in the foreground. Copies saved by other people and historical server backups can remain. To turn off the feature before triggering it, open Emergency deletion and confirm with your ordinary PIN and a fresh email code.

## Build from source

Use JDK 21, Android SDK command-line tools and Python 3.12. Set `JAVA_HOME` and `ANDROID_HOME`, and add `sdkmanager` and `adb` to `PATH`. Accept the Android SDK licenses locally before installing packages. The project uses the checked-in Gradle 8.14.3 wrapper with a SHA-256 distribution check, Android Gradle Plugin 8.13.2 and Kotlin 2.2.21. The minimum Android API is 26 and the compile and target API is 36.

The Matrix SDK is built from the source pinned for Android version `26.11.05`, with a small Vellivex interface extension exposing its existing device-to-device SAS verification. This keeps contact verification independent of encrypted room-key sharing. Follow the prerequisites and build instructions in [the SDK build README](sdk/README.md) before the Gradle command below. The build requires the generated complete SDK AAR; the unmodified published SDK does not support this app's verification call.

Run these commands from the repository root.

```sh
sdkmanager --install 'platform-tools' 'platforms;android-36' 'build-tools;35.0.0' 'build-tools;36.0.0'
cd apps/messenger/android
./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
```

The debug APKs are `apps/messenger/android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` for modern ARM phones and `app-x86_64-debug.apk` in the same directory for the emulator. They use the `com.vellivex.messenger.alpha` application ID and a local debug signer. The build commands recreate a debug APK from source. Release signing and binary reproducibility require separate verification.

A second Android phone can sign in with the account email and use its recovery key to establish a cross-signed session. Alpha 46 requires a single current device for automatic encryption. An extra signed-in device blocks new protected sends. A recovery key alone cannot restore the protected session or its local history.

For a remote private test, follow [the server deployment instructions](server/deploy/README.md). Build the release APK with `assembleRelease -PmessengerProductionServerUrl=https://YOUR_SERVICE_HOST` and sign it with the retained private release key. Release builds require this HTTPS origin and hide development server settings; they fail configuration if the origin is missing or invalid. Do not distribute an unsigned or placeholder-server release as ready to use.

## Recovery and moving phones

Your recovery key restores your account’s encryption keys. In this alpha, it may not restore any earlier messages.

Save the recovery key in a password manager or somewhere private and confirm its last four characters before opening messages. To update Messenger on an existing phone, stay signed in and install the new APK over the existing app. Keeping the same installation preserves its local keys; uninstalling the app or clearing its data removes them. Set up recovery while you still have access to that signed-in installation.

To link another Android phone, keep the original phone signed in. Use your email code and saved recovery key on the new one. Earlier messages remain hidden unless the new device can verify their sender. For a replacement phone, check your chats before signing out on the old phone. Signing out removes its local session and keys. Your email code alone cannot restore the encryption keys.

## Background alerts

After signing in, open **Your profile → Enable background alerts** and allow Android notifications. A quiet, ongoing notification shows the connection status and has a **Stop** action. By default, alerts contain a generic prompt to open Vellivex. Optional unlocked previews can show text. Quick replies can also show a name. Quiet hours silence new alerts on a weekly schedule. Denying notification permission leaves ordinary in-app messaging available.

The user-enabled foreground service uses the same SDK connection as the app and works without Google Play services. When alerts are enabled, Messenger asks Android to restore its connection after a restart or an in-place update. Android sleep and battery policies can delay delivery. If you force-stop Messenger, open it again. Check the connection notification before relying on background alerts. Events that cannot be decrypted when sync receives them may appear in the conversation later without an alert. This sideload alpha declares the specific foreground activity as `specialUse`; store distribution and physical-device delivery require further review.

## Run the isolated test server

From the repository root, create a virtual environment and start a fresh local Synapse instance. Keep this terminal open while testing.

```sh
python3.12 -m venv apps/messenger/server/.venv
. apps/messenger/server/.venv/bin/activate
python -m pip install -r apps/messenger/server/requirements.txt
messenger_state=$(mktemp -d)
python apps/messenger/server/dev_server.py \
  --state-dir "$messenger_state" --port 8008 --mailbox-port 8025
```

The server listens on loopback and accepts only synthetic `@example.test` addresses in this mode. The temporary directory stores a private mailbox key and the fixture state. Keep both local. The local runner is for development and automated tests.

Use another terminal to install the APK on one connected device or emulator. Add an `adb -s SERIAL` selector for each device if more than one is connected.

```sh
adb reverse tcp:8008 tcp:8008
adb install apps/messenger/android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

In the app, open **Test server settings** and enter `http://127.0.0.1:8008`. Request a code using a unique synthetic email. The local mailbox spool under the runner's `mail/` directory contains the one-time codes for the test. With a fresh runner and one request at a time, there is one new spool file per request. Open it locally and enter the eight-digit code. Use a different `@example.test` address for the second tester and exchange Vellivex IDs out of band. Keep the codes out of test reports.

Stop the local runner with Ctrl+C. Remove the fixture state after the test run and remove `adb reverse` rules for any devices you forwarded. The server fixture uses generated keys and local state. Keep those files out of source, logs and screenshots.

## Checks and release limits

To check the current build on stock Android and GrapheneOS, follow the [two-phone field test](docs/two-phone-field-test.md). It covers locked-screen alerts, Wi-Fi Direct range and reconnection, calls and attachments.

See the [architecture and trust boundaries](docs/architecture.md), [release acceptance checks](docs/release-acceptance.md) and [local server instructions](server/README.md). The release checklist tracks what was actually run. Passing a local smoke test cannot establish locked-device delivery, independent security assurance or stock Android and GrapheneOS behavior.

Original source is GPL-3.0-or-later. See the repository [LICENSE](../../LICENSE) and [NOTICE](../../NOTICE) for license and attribution information.
