# Messenger for Android · Alpha 50

Use this test release on both phones. Keep the existing app installed and install the signed update over it. Do not uninstall or clear app storage to fix an update. Keep your recovery key private.

## Try a sealed text

1. Open the same encrypted one-to-one chat on both phones. Wait for sync and recovery checks to finish. Verify the person and compare both contact security codes in person. Save the comparison on each phone.
2. Open **Sealed texts** from the chat menu. Read the publication notice before deciding whether to join. Both people must opt in separately. Publishing adds permanent hashes of an opaque account ID and its Matrix master key to a public history. Anyone who already knows the ID can check participation and follow changes.
3. On each phone publish the key and share a mailbox once. A regular end-to-end encrypted chat carries this setup. Keep the chat open to let pairing finish. Refresh the inbox after the other person shares. If either key looks wrong, stop and compare codes again.
4. Send fictional text from the sealed panel. Have the other phone check its inbox manually, then try a reply. Normal chat bubbles and notifications do not show sealed messages. A mailbox receipt tells you the server accepted the envelope. It cannot tell you whether anyone read it.
5. If delivery is uncertain, check the inbox and retry the pending envelope or discard the local copy. An accepted envelope may still arrive after you discard your copy. A sealed send never silently switches to an ordinary message.

## What changes

The sealed deposit sends encrypted data with an opaque destination, a delivery secret and a random identifier. It leaves out the sender’s Matrix account, session token and room ID. The recipient authenticates when collecting it. Both phones check the encrypted sender information against their existing paired chat. This is an experimental use of libsignal with pair-specific trust. It has no Signal service certificate or interoperability.

The operator can still observe setup, mailbox management, the receiving account, IP addresses, timing and sizes. It could infer who is talking. Ordinary texts, groups, files, calls and the call budgets are unchanged. Sealed texts use a separate manual inbox. Undelivered envelopes expire after seven days. Shorter display timers do not imply early deletion of encrypted envelopes on the server.

## Check the key history

The app checks the complete public log against a pinned Vellivex signing key. It saves the last signed checkpoint on the phone and compares checkpoints shared inside encrypted introductions and messages. A verified conflict pauses sealed messaging on this phone. A missing or stale view also prevents sending. Keep the phone signed in if you see a conflict. Signing out clears local comparison state. A new installation has no prior checkpoint.

Vellivex operates this log. This release has no independent witness signature requirement. Two isolated people could receive different histories until they compare them. The log covers participating accounts’ master keys only. It cannot vouch for someone’s identity or every device. An operator could keep returning an old, unchanged view. Other operators can [independently replay the public log](monitor.md) and retain checkpoints.

You can revoke the published key under **Profile** even without a verified chat. Do this before closing the account. Closing one mailbox stops delivery there. Revoking the published key adds a public revocation entry for the whole account. Historical entries remain in the log. Neither action recalls messages the other person has already received. The alpha log permits 1,024 entries overall with capacity reserved for revocations. Availability depends on the current test infrastructure.

Use fictional conversations. Alpha 50 adds optional sealed texts for manually verified one-to-one chats. Both phones must update, opt in, share mailboxes and check for messages manually. Publishing a key leaves permanent public hashes. The key log is operated by Vellivex and has no independent witness yet. Setup, network and timing information remain visible. This experimental release has not had an independent security audit.
