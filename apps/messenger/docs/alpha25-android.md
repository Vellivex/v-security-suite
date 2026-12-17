# Alpha 25 for Android

This is a private Standard test build. Install it over Alpha 22, 23 or 24 with the same signing certificate. Keep the old phone, recovery key and latest verified backup. Stop if Android asks for an uninstall or a storage reset. Use test accounts and invented content.

## In a conversation

- Select **Shared text timer** in a verified conversation. Its creator can set an expiry for new texts and replies on participating clients. The shorter of the shared and personal durations wins. A personal override cannot extend the shared limit. Deadlines start at the server event time. A failed settings check blocks sending. After a new member joins, the creator may need to set the timer again.
- The service sees a reference to a settings event. The duration travels inside an encrypted message. An older client, a previously queued message, an attachment, a V Cipher package or a saved copy can survive. Turning the timer off does not restore expired messages. Local removal does not erase other devices.
- Type an HTTPS link or share it from the browser. Choose **Add link preview** to edit a title and optional note. The recipient sees the actual destination and a sender-supplied caption. Preparing a card issues no web request. Opening it leaves Messenger. Previews are optional and unavailable for disappearing texts and replies.
- Open **Chat privacy** to choose independent direct-text and attachment arrival confirmations. They start off. A confirmation for a file records the message reaching a participating device. It says nothing about the file opening, downloading or being read.
- Open **Contact security code** on each phone. Compare all four lines independently or scan the other phone. Choose to remember a match only after checking it. The local comparison lasts until sign-out. A change, an unavailable required check or a conflict with the account service can suspend sending. Resolve differences with the other person before proceeding. A code cannot grant trust. This uses the Matrix SDK and the same service's key directory. Independent key transparency and a post-quantum messaging ratchet remain outstanding.
- [Show restored copies in verified chats](alpha25-restored-history.md). Search them alongside current messages and preview eligible attachments. A backup is a snapshot. Keep the original file and unlock code for any archive-only history.

## Groups and profiles

- New member labels travel inside encrypted notices. The service sees membership and event references. Earlier plaintext labels and room metadata can remain. A member can replace an earlier label. A person joining later may need it shared again.
- Choose a single-approval or reusable group link. The recipient still needs verification and approval. Replacing or revoking a link invalidates its token. A single-approval link is consumed before the invitation attempt, including if that attempt fails. Removing invite permission pauses an administrator’s link while that restriction applies. Revoke it explicitly for permanent removal.
- Choose the profile fields and up to ten verified contacts. Check each recipient before sending. Messenger sends a separate encrypted copy to each person. Recipients can keep the copies. Future changes stay local until shared again. A profile containing a photo is an attachment and can outlive a text timer.
- **Attach → Stickers** offers 24 built-in designs. Create up to 128 custom labels, edit, favourite or remove them, and send flattened images or animated GIFs. Custom designs and favourites stay in the local encrypted session store until sign-out.
- Pause and resume voice recording, stop to review and drag the playback slider to seek. Leaving an active recording cancels it. The per-file limit is 12 MiB. Voice notes allow 9 minutes 50 seconds of recorded audio. Imported videos allow five minutes.

## Calls and acceptance

**Calls** displays service availability. Share a call invitation with a verified participant as a link or QR code for 15 minutes, one hour or 24 hours. A changed group membership can invalidate the link. Use the audio output picker during a direct or three-person call on Android 12 or later. Relay-only calls require relay availability.

The configured limits are 100 chat members including the creator and outstanding invitations, and 20 call participants. More than three participants require a separately provisioned conference service. A local conference test does not demonstrate production capacity. Verify cross-network ringing, background delivery, two-way audio, camera switching, expiry, restored history and recovery on stock Android and GrapheneOS before wider use.

Use the Android checks in [the integration runner](../scripts/run-android-integration.sh) with isolated services. The accounts suite exercises comparisons, restore, shared timers and attachment confirmations. Repeat upgrades from 22, 23 and 24 independently. Check the signed package certificate and content separately from the debug emulator tests.
