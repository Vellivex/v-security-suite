# Vellivex Messenger Alpha 31 for Android

This is a test release. Use fictional conversations. Save your recovery key and check a separate backup before updating. Choose **Update** on both phones. Stop if Android asks you to remove the existing installation or clear storage.

## Calls

1. Put both phones on the same Wi-Fi. Call the second phone, answer and check speech in both directions. Reverse the roles. Repeat with a screen asleep while connecting.
2. For an incoming video call in Messenger, try **Answer without camera**. It uses your microphone and can display the other person's video. Your camera stays off for the whole call. The usual **Answer** can enable both microphone and camera.
3. Use **Mute** in the ongoing call notification while the screen is locked. Repeating that action must leave the microphone muted. Return to the call to unmute. Check that opening chats still requires your configured app lock.
4. With mobile data available, move one phone from Wi-Fi to mobile data while speaking. Allow up to 25 seconds for recovery. Both call setup and a later interruption share one automatic restart. A call can still fail if the networks have no usable route. The app must keep your microphone and camera choices.
5. With a PIN, the existing **Your profile → App Lock → Answer calls without app PIN** option lets someone holding your Android-unlocked phone answer a verified call. It starts off. Android device lock and permissions still apply.

Direct calling can reveal your network address to the other person. The optional **Help connect across networks** setting allows Cloudflare to see your address for discovery. **Always relay private calls** requires an available relay. A relay-only call must stop if the relay cannot be used. The public service currently supports at most three callers. The twenty-person conference runs separately in a test environment. Group calls stay on screen while active. Locking or leaving that group call ends your participation.

## Invitations and contacts

- Open **Requests** to review invitations. You can separate requests from the main list, check the actual inviter ID and review mutual verified groups before responding. A shared group or name is no proof of identity.
- Verify a direct contact by comparing the symbols or numbers over an independent channel. This phone automatically remembers the verified pair of account keys and checks later changes against it. A conflict can pause sending and calling. If you see a change, check the person and both codes independently before proceeding.
- You can still compare and save a code yourself. This also enables a fresh service check on opening the chat online or starting or answering a call. Automatic local checks do not establish first-contact trust or provide a public key transparency log.
- Open **Conversation options → Nickname and note** for a verified contact. You can find a conversation by its nickname. Notes stay out of search and shared profiles. The encrypted local details are tied to the contact key and removed on sign-out.

## Backups and photos

In **Chat backups**, choose **Check or restore backups** and select up to three files sharing one backup code. Check each result before choosing a copy. A failed check leaves your current restored history in place. Save the original files and separate codes securely. A full export depends on a synced chat list and available message keys. If a manual export asks about missing attachments, cancel and try again for the complete media. Daily copies require all eligible media.

An archive holds up to 50,000 entries, 16 MB of text and metadata, and 2 GB overall. Disappearing and view-once items and call activity are excluded. Old exported files cannot be recalled.

Edit individual photos in a selection before sending. You can crop, rotate, cover an area, blur, draw and undo edits. Check each photo and caption in the review screen. For confidential details use an opaque cover and inspect the result.

This app uses Matrix. It has not had an independent security audit. The two-phone checks are still required on GrapheneOS and standard Android.
