# Messenger Alpha 45 for Android

This is the test checklist for a development build. Use synthetic conversations. Check for a signed Alpha 45 installer before attempting an update.

## Update both phones

Save an encrypted copy under **Your profile → Chat backups** and keep your recovery key and backup code separately. Open the signed installer and choose **Update**. Stop if Android asks you to uninstall Messenger or clear its data. Use test conversations.

## Check delivery

Delivery confirmations start off. In a direct conversation, let a new message arrive before enabling **Confirm delivery of new direct texts**. Close the chat, send a second message from the other phone and check that only the second one gets a delivery confirmation. Keep read receipts off for this test.

New consent starts after the latest visible incoming event, even if the service clock leads this phone slightly. File and text permissions remain separate. Changed group membership requires a fresh choice. Very different clocks can prevent a new setting from taking effect. Older events which have never been visible may still arrive late. This update cannot recall an existing confirmation.

## Send to a private list

From the inbox menu, choose **Private list**. Select 2–99 verified direct contacts, set a maximum lifetime, review the exact IDs and send. Each recipient receives a separate encrypted text and replies privately. Leaving the screen clears the selection. Keep the screen open for large lists and private groups. The service can slow delivery. This phone waits for an explicit rate limit before trying the refused copy again. An uncertain response stops the batch. Check individual chats after an interruption because some copies may have arrived.

This action creates no shared group or shared roster. The service sees the individual connections and timing. Ordinary interactive groups still send membership to the service. This phone rechecks contact keys for each copy and compares the saved code with the service for manually compared contacts. Group actions also check the verified member identities when comparing the roster. A changed or unavailable key can stop an action. Compare keys independently before resuming.

## Try a private group

Choose **Private groups** in the inbox menu. Start a group with 2–99 other people. Check the full member list before sending. Everyone gets the list inside their encrypted copy. You need one verified direct chat with every other member to reply to everyone. Replying from a direct chat only replies to that person.

Open **Private groups** again and tap **Refresh replies**. The view uses the latest locally available messages in verified chats, up to 200 per chat and 1,000 group copies overall. It shows a conversation only while it can see a matching message from the creator. It skips expired, hidden, unverified and private reading-window messages. Recheck individual chats for missing or interrupted deliveries. Starting a new group creates a different conversation. A new list cannot remove earlier copies.

This mode is for timed texts. It does not create a shared room or submit a membership list as room state. The service sees separate direct conversations, message sizes and timing, and can infer membership. Members can share their copies. There is no guarantee that everyone received the same messages or that a participant saw the same list. Ordinary groups still use server-side membership for administration, invitations and calls.

## Check contact changes

Open **Contact checks**. The phone monitors verified contacts during sync, including while a chat is closed. Replacing a previously compared account key can interrupt trust even if an earlier key returns. Check the new code through a separate trusted channel. A sync notification cannot establish first-time trust. The phone can miss changes while disconnected or if the service withholds them.

## Recover several history files

Under **Your profile → Chat backups → Files → Check or restore backups**, check up to three backups made with the same code and choose to combine the verified backups. If a local archive exists, confirm its code separately. Exact duplicates collapse into one record. Conflicts or changed files stop the import. Check the oldest and newest messages and sample an attachment before removing any old files. Recovered copies are read-only. A backup may contain earlier versions of edited or deleted messages.

For inbox access, choose **Show in verified chats and search** when opening your local archive. You can also choose **Unlock restored chats** after a restore. Search for text from two verified conversations and check that results marked **Local backup** open at the correct read-only message. Choose **Lock history** and repeat the search. The local copies should disappear from the results. A key change, a blocked contact or an unavailable timer check can hide results. Unlocked history stays on this phone. Keep the original backups until you have checked the restored copies.

## Try a shared timer

Check a direct chat and a verified group. Compare expiry on both phones for a new text, a file, a location pin and a poll. Try sending a location to an external map from a timed card. The app should keep the coordinates inside the card.

Disconnect one phone, change the shared timer twice, then reconnect it. The phone checks for missing periods using room state references and encrypted notices from the verified creator. A reference alone cannot establish the timer. Older history can be inaccessible, including messages sent before joining a group. The shorter limit applies. An updated receiver can also apply a verified timer period to eligible older-client messages it observed. Missed changes, device clocks, saved files, old backups and sign-out can affect what remains. Private reading timers stay on the phone.

## Check calls

Keep **Always relay private calls** on if you need to hide your address from the other caller. A failed relay check never authorises a direct call. The server sees network addresses. Test a call with one phone on mobile data. Answer, speak in both directions, switch the screen off and restore the picture. Then swap phones. Android's own lock can still require authentication.

Ordinary calls support up to three people. Where the separate conference is available, verified trios can also choose it explicitly. Each person must join. The server checks availability and capacity at the time. A conference accepts at most 20 participants, with one room sharing 512 MiB. The ordinary relay has a separate 1 GiB aggregate limit across test accounts. Trial availability can end early. The Android app accepts the approved temporary Stockholm relay through 31 January 2027 at the latest.

## Security boundaries

The existing Matrix messaging protocol and Android permissions are unchanged. Local checks and the service’s own key lookup cannot establish independent key transparency. Live messages have no post-quantum protection. Private group copies do not hide the traffic pattern. There has been no independent security audit. See the [contact and group checks](alpha44-security.md) for the underlying trust model.
