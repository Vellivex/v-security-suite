# Messenger Alpha 46 for Android

This is a development build for tests with fictional messages. Check the release page for a signed installer before updating. Install the same version on each test phone. Use a different account on each phone.

## Start a conversation

Accept the invitation and open the chat. The first time you connect, the phones exchange keys automatically. You can still compare the contact code through another channel. A match on first use cannot establish the identity of the person behind a new account. If the saved identity changes or you reject a comparison, stop and check the contact.

The new format requires one current, signed device per account. Extra devices, stale registrations and changed device keys can block delivery. Removing a linked device or reinstalling may leave earlier content unavailable. Test with accounts whose data you can lose. Never sign out to troubleshoot a key change without considering that loss.

New text, replies, edits, polls, reactions, locations, attachment details and call invitations use the automatic session. The old manual setup screen is retired. An eligible untimed first text can wait on the sender's phone for the other phone to finish connecting. Review or cancel it in **Scheduled messages**. The queue checks the audience and timers again. A pending message older than 24 hours is held. A send with an unknown outcome needs review. Calls, previews, timed messages and files require the recipients' sessions to be ready when sent.

In a group where only admins can post, readers reply to setup requests through encrypted device messages. Those replies cannot carry chat content. Change the text size under **Chat appearance**. The app asks Android keyboards to skip personalised learning in its own text fields. Keyboards decide whether to honour this request. Android notification replies use a separate system field.

## What to test

1. Start a direct chat with no code comparison. Exchange text both ways, reply, edit, react, send a timed message, then close and reopen both apps. Confirm there is no setup message in the conversation.
2. Repeat with a photo, voice note, video, document and view-once attachment. Confirm titles, file details and keys are absent from the outer message. Clear the conversation and check it stays clear after restart.
3. Invite a group member and send before and after they join. A pending invitee should receive no group content keys. After a departure, test a new group message and confirm the former member cannot open it. Exercise a large group and a spotty connection.
4. Place a voice call and a video call on two physical phones. Test screen off, incoming answer, camera switching, mute, network handoff, ending and starting again. Repeat with three people. Test a supported conference separately. If media protection fails, the call must stop.
5. Decline a comparison, change a test identity, link another device and interrupt setup. Confirm sending pauses. Confirm later sends never post an earlier message whose delivery was uncertain.

## Protection and limits

The app uses the pinned libsignal implementation for hybrid post-quantum session establishment inside Matrix. Identity checks require the SDK and authenticated device directory to agree. Groups encrypt content once with a random AES-256-GCM key and protect that key separately for each joined recipient. Large envelopes can use the existing encrypted media transport. Files use the existing Matrix encrypted-file format. Their metadata and decryption material travel inside the protected message. Notes to Self use this installation's protected key.

Direct and three-person calls use the bundled LiveKit worker for media frames. Eligible conference devices exchange media keys through protected, device-addressed messages. These mechanisms use symmetric encryption for content. They do not make every network layer post-quantum or conceal account identifiers, membership, timing and traffic volume from the service.

Alpha 46 does not repeat the Alpha 45 inbox reset. Earlier content retains its original protection. The live key state is bound to this installation. Local history storage is bounded, and a sign-out, lost phone or recovery on a new device may prevent reading an earlier conversation. A backup is not a copy of a live session.

The test limits remain 100 people per group, 12 MiB per attachment, three people in a regular call and up to 20 in the separate conference trial. Room capacity and actual simultaneous media are different tests. No independent security review or full equivalence with Signal is claimed.
