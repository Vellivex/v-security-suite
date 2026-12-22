# Vellivex Messenger Alpha 40 for Android

This test build addresses calls that ring and then stay on **Connecting** or **Waiting for audio**. A real call on your phones is the check that matters. Use fictional chats and test accounts.

## Check a real call

1. Keep a current backup and save its recovery key separately. On both phones, install the signed update over Messenger. Stop if Android asks you to uninstall or clear storage.
2. Check microphone permission for Messenger and the Android microphone privacy switch. Leave **Calls → Call settings → Always relay private calls** on. Relay-only calls never switch to a direct route.
3. With both phones unlocked on the same Wi-Fi, place a voice call and answer. Have each person say a different number and ask the other person to repeat it. Try switching one screen off for a minute and calling back the other way.
4. If a call stalls, note the line under **Connecting** on each phone. Keep contact details and chat contents private. A successful relay self-test uses generated sound on one phone. It cannot verify the microphones, speakers or call setup between two phones.

| What the phone shows | What to check |
| --- | --- |
| Microphone input is paused or this phone has not sent audio | Check microphone access on that phone. Close other apps using the microphone. |
| This phone sent audio and is waiting | Check the other phone’s microphone and connection. |
| Audio arrived but the track has not started | Check for an Android System WebView update. |
| Audio paused | Tap **Resume audio** to restart playback. |
| Relay busy | Wait briefly before starting another call. |

When one verified relay route is ready, setup can proceed while Android finishes looking for routes. A detached player can reconnect to the active audio track. A stalled audio check can now give way to a fresh check. The app can retry a lost signalling acknowledgement once using the same encrypted data after checking the peer again. A silent relay self-test can try the matching TCP route within its original time limit.

The relay sees IP addresses. Signed-in testers share 1 GiB through 31 December 2026 or until used up. Ordinary calls support up to three people. A separate trial allows one conference of up to 20 verified participants. The server sees group membership and IP addresses. The conference trial can close early and has a separate 512 MiB allowance for media and local control traffic.

## After reading

In a verified one-to-one conversation, open **Timer for incoming texts → After reading**. Select a duration for new texts. A message starts its own countdown when it comes into view in an open, focused chat. The phone must be connected and able to save the timer. A sender’s earlier deadline or your fixed incoming limit still applies, even while unread. The read receipt setting is independent.

The timer applies to text on this phone only. Signing out clears local timers. Older versions, backups and other devices may retain copies. Group messages and attachments are outside this setting.

## Reading settings and menus

Settings and pop-ups use light text on dark panels. Check the profile, chat menu, message actions and search filters. Unavailable menu entries have a separate lighter grey label and remain disabled.

## Groups and notifications

Review the selected IDs before creating a group. If a verified identity changes, select that person again. A displayed group QR code closes after a minute or when you leave the app. Anyone with a copy may still have the link. The server can see invitations and group membership.

After you tap Answer, the app waits briefly for Android to finish unlocking. Phone and app lock requirements still apply. When connectivity returns during a long retry delay, the background service can try again after the current five-second minimum. This requires background delivery to be enabled. Android battery controls and network conditions can still delay alerts.
