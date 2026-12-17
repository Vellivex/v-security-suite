# Alpha24 for Android

This is a private test build. Keep your existing recovery key. Use test accounts and invented content. Install over Alpha22 or Alpha23. If the phone asks you to uninstall or clear storage, stop to protect your keys.

## Messages and contacts

- Open **Contact security code** in the direct conversation menu. On the other phone, open the same screen for your chat. Compare every line over a trusted channel or scan the other screen in person. The app compares the latest keys known to the Matrix SDK, which can include cached keys. Each QR holds a fingerprint of both account identities and the display direction. Comparing the code never grants trust. New contacts still compare the Matrix verification symbols or numbers. If a verified key changes, check with the other person independently before approving anything.
- Open **Chat safety** and choose where to block a contact or group. A local block lasts until sign-out. If you choose account-wide blocking, the service stores those identifiers and linked phones retrieve them. Simultaneous edits can overwrite each other. Reconnect and check the saved list on each phone after changes.
- Search in a chat and use the filters, match count and arrows to move between results. Load earlier messages to extend the search, up to 5,000. Searching does not reveal spoiler text.
- A timer for incoming direct texts hides eligible new texts on this phone based on server timestamps. It leaves earlier deadlines in place when switched off. The rule ends at sign-out. Other phones, server history and saved copies can still hold the messages.
- [Choose and caption up to ten photos](android-photo-batches.md). Check any interrupted sends before retrying.

## Groups and calls

The service sees group membership, labels and an event reference. New group names and descriptions travel inside encrypted events. People joining or rejoining see a generic title until verification and a sync from the creator. A creator returning without access to earlier group details can confirm a replacement name. That action clears the old description. Earlier unencrypted names can remain in history. Check that invitations stay generic and a blocked or unverified member cannot see an updated profile.

For a conference, check the participant list, raise a hand, send a reaction, mute audio and switch video. Audio output selection requires Android 12 or later. In a video call, use the local video tile to switch camera. Gestures are temporary encrypted device messages. Reactions expire after three seconds and hands after 45 seconds. Only use test accounts on an approved conference service. The chat limit is 100 including reserved invitations. Conference mode has a 20-person limit. The existing three-person mode remains the maximum on a server without conferencing.

## Daily encrypted backups

1. In the history tools, enable daily backups, save the separate 64-character code securely and re-enter it. Choose a new folder that supports persistent Android access, writing and reading. A cloud folder requires an Android document provider with those capabilities. The provider can see file names, sizes and timing.
2. Android schedules the task on an unmetered network when battery and storage permit. After the first device unlock following a reboot, a scheduled backup can run while the Messenger PIN screen is locked. The worker checks the latest block list and room state. It can defer a backup while waiting for messages to decrypt or the room list to settle. Check the last verified backup before relying on it. The app reads the encrypted file back and checks its digest before rotating the three most recent verified copies for the schedule. Interrupted writes or failed cleanup may leave additional files.
3. Test the newest file and its code on a phone recovered to the same account. Restored content opens in a searchable archive separate from current conversations. Timed, hidden, view-once and some former-member content are excluded. Files that were unavailable during export may be missing. Anyone with a copy and its code can read it.
4. Disable the schedule or sign out. Future backups should stop. Previously exported copies remain in the selected folder.

## Before wider use

Repeat the [combined phone checks](alpha23-android.md#one-combined-phone-test) on stock Android and GrapheneOS. Use Wi-Fi and mobile data. Confirm that the relay and conference services are available. Remote device sign-out needs the matching account service and proxy routes. A successful sign-out invalidates a session. It cannot delete an offline phone’s saved files.

The app continues to use Matrix end-to-end encryption. The contact code is an additional manual comparison. The system does not implement a transparent key directory, a post-quantum messaging ratchet or confidential group membership.
