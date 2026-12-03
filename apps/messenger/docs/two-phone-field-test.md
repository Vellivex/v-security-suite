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

1. Start on the same Wi-Fi network with internet access. From a verified direct chat, start a voice call while the other phone is locked. Tap **Answer**, unlock if prompted and speak in both directions. Once connected, lock the calling phone, wait 30 seconds and speak again. Use the ongoing notification to end the call and check that the other phone disconnects. Reverse the roles and try **Decline**.
2. Repeat with a video call. Check that each phone can see and hear the other. Lock one phone. The camera should stop sharing while audio continues. Unlock, return to Messenger and tap **Camera on**. Verify remote video resumes. End the call and check that the microphone and camera indicators turn off.
3. Leave one phone on Wi-Fi and switch the other to mobile data. Repeat the voice test with **Help connect across networks** enabled on both phones. Record whether a connection was established and survived locking. An unconfigured media relay can prevent calls on some networks.
4. Send a fictional photo, a voice note and a built-in GIF. Open each on the receiving phone. The normal attachment path should keep the chat unlocked. Record each observed pass, failure or untested step.

## Everyday chat

1. Start a one-hour timer from **Timer for next text** and send a distinctive test phrase. Do this first so the timer runs during the other checks. At expiry, reopen the conversation on both updated phones and search for the phrase. It should disappear from both timelines and search results. Recipients can still have copies they saved.
2. Send a second message without a timer. Open its message menu, choose **Edit**, correct a word and save. Check the correction on the other phone. Choose **Search conversation** and search for the corrected word. Use **Search earlier messages** to check older history.
3. Send a test file between 5 and 10 MiB and open it on the other phone. Use the GIF picker to search for and send an animation. If you have a second verified conversation, use **Forward** on the attachment and open the forwarded copy there.

## Hardened tools

1. On each existing complimentary account, open **Hardened tools** and tap **Refresh Hardened access**. Check for **Hardened is included free with this account.** No payment details are needed.
2. Open each entry and use the tool's Back control to return to Messenger. Check V Cipher, VVault, VRelay, VGuard, VMail, VNumber, Vellivex Call, VPhone, VDecoy, VKey and VPhone Private. Check that online tools open inside Messenger. A tool can request approval to use your verified Vellivex account, or an email code on first sign-in.
3. Encrypt fictional text in VVault and pass the encrypted package to VRelay. For V Cipher, use the separate offline Vault and the sealed-package test above. Keep real recovery material and account verification codes out of the test.

## Three-person calls

This part takes three signed-in participants. Two phones cover the direct voice, video, off-grid and attachment checks above.

1. Open a group with exactly three verified members. Start a **Group voice call** while one participant is in another chat and the other has locked their phone. Both should receive an invitation. Decline the first call, then start another and choose **Join** on both receiving phones. Speak in turn and check each of the other two participants can hear you.
2. Repeat with **Group video call** and check each participant can see both others. Keep the group call open throughout. Mute and unmute one phone, then end the call and confirm the camera and microphone indicators clear.
