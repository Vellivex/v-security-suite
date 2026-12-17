# Alpha23 for Android

This is a Standard test build. Keep the existing installation and your recovery key. Use test accounts and fictional conversations. If Android asks you to uninstall the app, stop. Uninstalling or clearing storage can destroy local keys.

## What to try

- In Messages, search by name or ID, choose Unread, Groups or Archived, or create a folder. Open Note to Self for encrypted text and files. Use the conversation menu to archive a chat, mark it unread, or change its colour and wallpaper.
- In your profile, add a name, photo and About text. Choose when to send a copy to a verified contact. Profile details, folders and wallpapers are local. A profile you have sent remains with its recipient.
- Format a message, hide text behind a spoiler, add an emoji reaction, schedule text, or pin up to three messages. Use a custom timer for outgoing texts. Scheduling depends on this phone, a network connection and Android background work. A change of audience, verification keys or default timer can hold delivery for review. Check the scheduled list before retrying an uncertain send.
- Set delivery confirmations independently of read receipts. Both start off. A confirmation means that an updated, opted-in peer processed an eligible direct text. A missing confirmation does not prove that delivery failed. Timed texts disappear from the updated app's view. Encrypted records and copies can remain.
- Take a photo or short video, blur part of a photo, share files from Android, pick an offline sticker or send separate copies to verified conversations. HTTPS cards are generated locally from the address. Files must fit within 12 MiB each. Imported video is limited to five minutes and recorded voice notes to nine minutes and fifty seconds.
- In a group, change posting permissions, manage admins and members, add a description or labels, mention someone and close a poll you created. A group link or QR code lets an existing verified contact request admission. The creator still approves requests. At most 100 members and pending invites can occupy places.
- Try [calling controls](alpha23-calls.md). Call links work for verified chat members. Test with a maximum of 20 people in conference mode. The recent-call shortcuts are optional and temporary.
- Block a person or group, report abuse, remove a message locally, or request removal of your own messages within 24 hours. Blocks and local deletions apply on this phone until sign-out. Check each linked device separately. Messages already queued can still arrive. Removing a message cannot erase a recipient's saved copy.
- Use Move your chat history to export an encrypted file. Keep its separate backup code away from the file. On a second phone recover the same account first, then open the file with that code. Check the export counts and open a sample attachment before relying on the archive. It is a separate, searchable history. It omits hidden, timed and view-once content, along with messages from former group members and can omit unavailable media. There is no automatic cloud backup.

## One combined phone test

1. With two synthetic accounts on the previous version, exchange a message and file. Upgrade in place on both a stock Android phone and a GrapheneOS phone. Confirm the PIN, verification status and original history survive a restart.
2. With background alerts on, test locked delivery, missed calls, answering and declining in each direction over Wi-Fi and mobile data. Check a scheduled message after restart and confirm a cancelled one stays unsent. Check that opening attachments and playing voice notes do not trigger repeated PIN prompts.
3. Verify the controls above, then repeat with a blocked member, an unverified member and a changed group. Confirm a changed group holds a queued schedule. Check that device sign-out disconnects only the selected test device. Keep the original phone signed in until recovery and history have been checked.
4. On an isolated service check a 100-person group, a three-person call, and a conference with 20 independent media endpoints. Confirm that a 101st member and a 21st caller cannot enter when full.

## Service and privacy boundaries

Remote sign-out requires the matching accounts service and reverse proxy update. It requires an email challenge. Validate with disposable accounts before using it on an existing installation. Calls need an operational relay or conference service for the relevant mode. Relay-only mode fails closed without a relay.

The app retains Matrix end-to-end encryption and manual contact verification. The server can see group names and membership. This build does not implement Signal's private groups, automatic key verification or post-quantum ratchet. No claim of equivalent security or independent audit is made.
