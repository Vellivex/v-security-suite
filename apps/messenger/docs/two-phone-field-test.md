# Messenger two-phone field test

Use the same candidate on both phones, a stock Android phone and a GrapheneOS Pixel if available. Separate test accounts are needed for internet calls and messages. Nearby text can be tested from the sign-in screen. Record each phone model, OS build, app version code and test time. Use fictional text and media. Keep account IDs, contact details, PINs, recovery keys and screenshots of verification codes out of the report.

## Locked-screen messages

1. Give both phones a secure screen lock. Sign in, complete recovery, accept a direct chat invitation and compare the verification symbols in person. Send one message each way. Start with the receiving phone’s ordinary battery settings. On GrapheneOS, use an active user profile and allow Vellivex’s Network permission. Record Do Not Disturb, battery saver and whether the OS permits lock-screen notifications. [GrapheneOS Network permission and user profiles](https://grapheneos.org/features#network-permission-toggle)
2. In the receiving phone’s profile, enable background alerts and grant notification permission. Check the ongoing connection notification. Leave text previews off. Press Home, lock the phone, leave it unplugged and idle for 15 minutes, then send a numbered message. Without unlocking, note its send time, alert time, sound, vibration and visible wording. The permitted alert reads **New Vellivex message**. Check that sender, room and message text stay private. Unlock, open the alert and confirm the message arrives once. Repeat with the phones’ roles reversed.
3. In the chat menu, open **Notifications** and enable **Mute this conversation**. Repeat the locked send and check that the message arrives in chat silently. Unmute and repeat. In the profile, open **Sound and vibration**, change the incoming channel and repeat. If testing unlocked text previews, use a fictional marker and check it disappears on locking. Enable **App Lock**, send again and check that the notification stays generic and opening it requires the ordinary Messenger PIN.
4. While alerts are enabled, reboot the receiving phone, unlock the Android profile once and leave Messenger closed. Wait for the connection notification and send again. Separately force-stop Messenger on the test phone. Record delivery before and after reopening it. Test a temporary network outage and restoration. Record separately whether the alert appeared while locked, after unlocking or only after opening Messenger.

## Nearby range and reconnection

1. Leave Wi-Fi on, disconnect both phones from internet access and open **Nearby text** from the inbox menu on each. Keep both screens open. Choose **Start nearby text**, grant the requested nearby permission and use **Search for phones**. Connect to the other phone. Both testers must compare all eight fingerprint groups in both directions and confirm before sending.
2. Exchange numbered texts and check for **Received on other phone**. Slowly increase separation along a safe route. Record approximate distance, indoor walls or outdoor conditions, and the last acknowledged message. When the link drops, queue another marker and check it has no receipt.
3. Return together without leaving the Nearby screens. Search and reconnect to the same phones, complete any fingerprint confirmation and check the queued text arrives exactly once. End the session and reopen it. The nearby history and queue should be empty. Record the observed range and reconnect time for this pair of phones.

### Carry a sealed package offline

This optional test needs Android 10 or later on both phones and a disposable V Cipher message package already sealed for a test Vault. Keep Wi-Fi on and internet access off throughout the handoff.

1. On both phones, open **Nearby text → Offline package relay**. Enable encrypted relay storage with the phone's existing Messenger App Lock. On the sending phone, import the sealed test package and note its remaining hops.
2. Start Nearby, connect the phones and compare both fingerprints as above. Enable package exchange on both screens. On the sender tap **Offer to this phone**. On the receiver decline the first offer and confirm the queue stays empty. Repeat the offer, then choose **Accept and store**. Check that the sender reports storage at the next phone. The receiving copy should have one fewer hop.
3. Close and reopen Nearby on the receiver. Open **Offline package relay** and check that the sealed copy is still there. For a destination test, use **Show Vault QR** and open the test message in the matching offline Vault. Record next-phone storage and successful Vault opening as separate results. The testers can remove the disposable stored copy when finished.

## Calls and attachments

On the same Wi-Fi with internet access, open the verified direct chat on both phones. Try a voice call and a video call. Verify the consent prompt, permission denial, answer and decline paths. Confirm intelligible two-way audio, remote video and that pressing Home or ending the call releases camera and microphone. Send a fictional photo and a short voice note, open both on the receiving phone and check that each shows the correct sender. Record the outcome of each check as passed, failed or untested.
