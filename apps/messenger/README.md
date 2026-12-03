# Vellivex Messenger Android alpha

Messenger is an Android source alpha for one-to-one and private group text conversations. The core is free. Use fictional conversations when testing the app or the local server described below.

The app signs in with an email code, lets you share a Vellivex ID as a QR code or Matrix link, and uses the ID to invite one contact. Accept the invitation, then compare the verification symbols or numbers over an independent channel before sending text. The verification dialog establishes trust separately from sharing an ID.

## Everyday messages and media

The message menu includes **Reply**, **React**, **Edit** for your own delivered text, and **Forward** to another verified conversation. Forwarded attachments are re-encrypted for the destination. Open **Conversation options → Search conversation** to find a sender, filename or text. Choose **Search earlier messages** to load more of the conversation.

Use **Conversation options → Timer for next text** to hide one outgoing text after one hour, one day or seven days. The timer starts when the server receives it. Updated Messenger clients hide expired text even after reopening the conversation. Search and notification previews omit timed text. Earlier clients see a generic placeholder. Encrypted history, backups and a recipient’s saved copies can remain.

Open **Attach → Search built-in GIFs** for ten searchable animations that work without an external GIF service. **GIF** still lets you pick a file from the phone. With an updated homeserver, Messenger accepts attachments up to 12 MiB and videos up to five minutes within that size. Previous pilot servers retain their existing 5 MiB limit.

## Private group chats

Everyone in a group needs Alpha13 or later. Start a new conversation, choose **New group**, enter a name and select at least two verified contacts. A group can have up to 32 people including its creator. Each person can accept or decline the invitation. Open the member list to see who has joined, check verification, or leave. The creator can invite more verified contacts from the same service.

Group messages use Matrix end-to-end encryption. Senders need a connection and verified contacts in the group. If someone needs verification, open a direct conversation with them and compare the verification codes. The homeserver can see group names and membership, so choose a name you are comfortable sharing with it. New members receive messages sent after joining.

## Voice and video calls

Open a verified direct chat and tap **Voice call** or **Video call**. On Alpha20, the other person sees **Answer** and **Decline** even when they are in their inbox or another conversation. Android asks for microphone access the first time they answer a voice call, and for camera access when answering a video call.

To receive a call while Messenger is in the background, enable **Your profile → Enable background alerts** and allow Android notifications. With App Lock on, tapping **Answer** takes you through your usual unlock before Messenger connects. You can decline from the call notification.

For a first test, connect both phones to the same Wi-Fi network. On different networks, each person can opt in to **Help connect across networks**. This allows Cloudflare STUN discovery and, when the Messenger homeserver supplies short-lived credentials, a Vellivex TURN relay for encrypted media. Each participant controls their own setting. Networks that block direct connections need a working relay.

An established one-to-one call can continue carrying audio when you press Home or lock the phone. The ongoing call notification can end the call. For video, Messenger releases the camera when you leave the call screen. Return to Messenger, unlock if prompted and tap **Camera on** to start sharing video again.

Three-person voice and video calls are available on a server with group calls enabled. Create a private group containing exactly three joined and verified accounts. Open that conversation on all three devices, start a group voice or video call, and have each participant accept. Keep that conversation open during the call. Each phone can independently choose whether to use network discovery.

## App Lock

Open **Your profile → App Lock** to choose a separate six-digit Messenger PIN for this phone. Once enabled, Messenger asks you to unlock when returning to the app, including from an invitation or a notification. If you have enrolled a strong biometric on the phone, you can enable it as a shortcut. Changing the PIN or turning off App Lock requires the current PIN. Your email code and account recovery key cannot reset the local PIN.

App Lock protects access to the app on an unlocked phone. The background service can still receive messages and post the generic alert if you have enabled background alerts.

### Emergency deletion

Alpha14 adds an optional emergency PIN. To set it up, sign in, confirm account recovery and open **Your profile → App Lock → Emergency deletion**. Use your ordinary Messenger PIN, the fresh verification code sent to your account email and a different six-digit emergency PIN. Setup requires a connection to a homeserver that supports erasure. Keep the emergency PIN private. Entering it on the Messenger lock screen starts permanent deletion immediately.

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

This alpha supports one active, cross-signed phone per account. For contact verification the SDK refuses to choose silently between multiple eligible devices.

For a remote private test, follow [the server deployment instructions](server/deploy/README.md). Build the release APK with `assembleRelease -PmessengerProductionServerUrl=https://YOUR_SERVICE_HOST` and sign it with the retained private release key. Release builds require this HTTPS origin and hide development server settings; they fail configuration if the origin is missing or invalid. Do not distribute an unsigned or placeholder-server release as ready to use.

## Recovery and moving phones

Your recovery key restores your account’s encryption keys. In this alpha, it may not restore any earlier messages.

Save the recovery key in a password manager or somewhere private and confirm its last four characters before opening messages. To update Messenger on an existing phone, stay signed in and install the new APK over the existing app. Keeping the same installation preserves its local keys; uninstalling the app or clearing its data removes them. Set up recovery while you still have access to that signed-in installation.

To move phones, save the key and complete **Sign out** on the old phone while it is online. Signing out removes that phone’s local session and keys, and the app warns about the history limitation before confirmation. Then use your email code and saved recovery key on the new phone. A second trusted phone keeps the conversation view locked until that phone signs out. Earlier messages remain hidden unless they pass the normal sender and verified-device checks. If you lose both the recovery key and access to your trusted phone, an email code alone cannot restore your account’s encryption keys.

## Background alerts

After signing in, open **Your profile → Enable background alerts** and allow Android notifications. A quiet, ongoing notification shows the connection status and has a **Stop** action. Incoming alerts contain only a generic prompt to open Vellivex. They include neither messages nor contact names. Denying notification permission leaves ordinary in-app messaging available.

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
