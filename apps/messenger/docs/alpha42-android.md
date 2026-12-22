# Vellivex Messenger Alpha 42 for Android

Use fictional conversations while testing. Back up your chats and keep the recovery key separately. Install the signed APK over the existing app on both phones. Stop if Android asks you to uninstall Messenger or clear its storage.

## Place an actual voice call

If both relay tests already passed, go straight to a voice call. On both phones, open **Calls → Call settings** and turn on **Always relay private calls**. Call a verified contact. Answer and have each person repeat a different number. Turn one screen off for a minute, then try a call back. If it stalls, note the line below **Connecting** on each phone. Keep contact details, logs and chat contents private.

If both phones display **Relay assigned**, the connection between relay routes is still pending. On the one automatic retry, a phone that never paired can try both advertised transports together. One phone can use UDP and the other TCP. **Relay connected** means the network paired and encrypted audio setup is still pending. A delayed service response no longer holds a ready connection offer or answer behind it.

When TCP carries audio during a relay check or a one-to-one relay call, Messenger can try TCP first for up to ten minutes on that same network. This temporary choice stays in memory. The app still needs fresh relay access and a matching pair of routes. It can try the other transport on the same relay. Relay-only calls never switch to a direct connection.

The relay sees IP addresses. Signed-in testers share 1 GiB through 31 December 2026 or until used up. Direct connections can reveal IP addresses to contacts. Ordinary calls support up to three people. A separate Stockholm trial is limited to one conference of up to 20 verified participants with 512 MiB of measured media and local control traffic. Both trials can end early.

## Review a group call

Before joining a conference, choose **Review verified IDs** to inspect the joined members and invitations. If the group changes before the call opens, check the updated list again. Members can still join or leave during a call.

## Check an incoming attachment

In a verified one-to-one chat, open **Timers for incoming messages → Incoming attachments**. Select a duration. Ask the contact to send a new photo or file. The timer starts when the server receives it. Check that the preview closes at expiry, even if you opened it shortly before the deadline. If the sender set a shorter timer, that one wins.

This setting starts off. Text and attachment timers are separate. Switching this limit off keeps previously assigned deadlines. Signing out clears local rules and can make older content visible again. Other phones, saved files and encrypted history can retain copies.

## Open a restored message

Unlock a restored history file. In its search results use **Search only this chat** and **Open in verified chat**. From inside that conversation, choose **Jump to restored copy**. Check the restored date and sender label. The archived copy remains read-only. It cannot overwrite a current message, even when both have the same identifier. Live chat read receipt settings still apply when the conversation opens.

## Check a contact

Compare verification symbols with your contact independently. Messenger rechecks known identity keys and current verification when opening a direct conversation. A change or an unavailable verification can block sending. If the contact changes phones, check the new identity together before trusting it.

These checks use information available to your device and any comparison you explicitly saved. The Matrix service still knows group membership and invitations. This test build has no independently audited key directory or post-quantum messaging protocol. Avoid sensitive conversations.
