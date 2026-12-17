# Messenger Alpha 27 for Android

Use test accounts. Make a verified backup and keep your account recovery key before updating. Install over the existing app. Stop if Android asks to remove it or clear storage.

## Answer from a locked phone

1. Enable App Lock and background alerts. In your profile, check that Android allows messages and calls separately. **Test message notification** posts a local alert on this phone for 30 seconds. It tests the Android channel only. It cannot verify a remote message or call.
2. With the app in the background, call from another verified phone. Open the notification, press Answer, unlock Android if necessary and enter the Messenger PIN. Use either **Unlock** or the keyboard’s **Done** action. Entering digits alone must never unlock the app. A partial PIN must remain editable.
3. Confirm two-way speech and try a video call. After three minutes, interrupt the network briefly, keep the microphone muted or turn off the camera and reconnect. A long interruption can still end the call.
4. Repeat over mobile data and Wi-Fi on both Android and GrapheneOS. Test both phones after a restart. Keep a force-stopped app separate from these tests. Android can require you to open it again.

While background alerts are enabled and running, a failed saved-session restore can retry on the same network with a gradually increasing pause, up to five minutes. A network change can bring the next attempt forward. Existing privacy and sign-out checks still apply.

## Move older messages

Open **Chat backups** on the original account. After restoring a backup, use **Combine with another backup** while connected. Verify both backup codes. Keep the two original files and their codes. The combined copy on the phone uses the first archive’s code. Combining files does not send messages or add historical copies to scheduled exports. Check a shared message, an older photo and a newer message. A wrong code or an inaccessible chat must leave the prior archive intact.

## Check contacts and groups

A confirmed conflict involving a saved contact comparison pauses sending and new calls. Verify the new code with the other person over an independent channel before confirming it. Reopening a conversation should never dismiss an unresolved conflict.

A group creator can replace a legacy name still visible to the server after an interrupted profile update. Earlier events may still contain it. The homeserver can see who belongs to a Matrix room.

## Limits

A conference-capable server is required above three callers. The server's optional room limit restricts concurrent conferences. It does not measure or cap traffic. The 20-person trials use test infrastructure. They do not certify performance on mobile networks. This build retains the Matrix messaging protocol. It has no independent key transparency service or post-quantum messaging ratchet.
