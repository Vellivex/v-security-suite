# Restored messages in Android chats

After restoring or reopening an encrypted backup, select **Show in verified chats**. The conversation menu can reopen the archive, jump to the first additional copy, or hide copies in all chats. The in-chat view locks when Messenger pauses. The encrypted archive stays on the phone until removed or signed out.

The app checks the recovered account, local session, exact room ID, sender, verification, sync and safety rules. Room names never establish a match. Search includes eligible local copies. A live event supersedes a copy with the same ID. The archive remains a snapshot, so changes made elsewhere after export may be absent. Sender names and dates in a backup are recorded claims.

Restored copies remain read-only. They have no Matrix actions, receipts or delivery state and never feed subsequent exports. Use the archive reader for unmatched history that still passes its access checks, or to save an attachment explicitly. Keep the original encrypted backup if older items must be retained.

## Device checks

1. Use test accounts and make a backup with a verified chat, an attachment, a timed message and a second room with the same title. Recover onto a second phone. Confirm the wrong code fails without replacing the saved archive.
2. Unlock the correct file. Find a restored text and filename in conversation search, preview the file, then jump to a pinned live message. Check that a live event appears only once and that no copied row offers reply, forwarding or pin actions.
3. Confirm that the similarly named room and timed message do not appear. Block the sender or revoke verification. Confirm copies and search results disappear. Switch apps, return and check that unlocking again requires the code.
4. Confirm the other phone sees no new messages from restore. Make another backup and verify that any archive-only rows were excluded. Sign out and verify that the local archive is removed.

The JVM tests cover the encrypted round trip, matching, privacy, superseded copies and search. The synthetic homeserver test covers recovery across stores, attachment access and sign-out. Run device checks separately before claiming phone acceptance.
