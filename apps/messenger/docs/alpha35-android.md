# Vellivex Messenger Alpha 35 for Android

This is a test release. Keep your recovery key and a backup. Install the update over the existing alpha on both phones. Stop if Android asks you to remove the app or clear its data. Use fictional conversations when testing.

## Calling on the same Wi-Fi

Answer a voice call on a normal home Wi-Fi network. Once permissions are granted, Messenger claims the call during the tap, before a screen-off event can interrupt the next screen. A retry can now use its own connection even if the previous attempt failed. Each phone still needs a usable route and microphone access.

Read the second line under **Connecting**. Waiting for the other phone means a reply is outstanding. Testing a route means the phones are trying to reach each other. Some networks isolate devices on the same Wi-Fi, particularly guest networks. Waiting for audio means they connected but sound has yet to arrive. If a call fails, record that line and whether either person could hear the other.

Speak on both phones, then turn one screen off for a minute. Switch caller and recipient, try your preferred App Lock setting and answer from a notification. Check video with the camera off, then try a Wi-Fi to mobile call. Keep the phone unlocked when granting Android permissions. The optional Messenger PIN setting does not remove Android’s device lock.

**Calls → Help connect across networks** allows Cloudflare to see your IP address for discovery. Try it on both phones if appropriate. Direct calls can disclose your IP address to the other participant. If you need to conceal it, leave **Always relay private calls** on. This needs a working relay. Public calls support up to three people. An isolated larger conference test does not establish live capacity.

## Notifications

Tap your initials and choose **Enable background alerts**. Check the individual message and call settings in Android. **Test message notification** checks this phone’s message channel and sound. It does not contact another person. If the connection stops after a network interruption, Messenger checks the saved session again. Android may delay delivery during sleep. Reopen Messenger after force-stopping it.

**Quiet hours** follows this phone’s clock. Pick start and end times and the days on which quiet hours begin. A Friday night schedule can continue into Saturday morning. **Let calls ring** leaves other call restrictions and chat mutes in place. Messages still arrive silently. Ending the schedule does not replay old alerts. Turning quiet hours off removes the schedule.

**Reply from notifications** is off by default. It requires unlocked text previews, a secure screen lock and App Lock off. Enabling it can show the sender’s name. Notification history, connected devices and apps with notification access may see alerts. Apps with access may act on them. Keep both options off if you want generic alerts.

Only eligible verified one-to-one texts can offer a reply. The phone must be unlocked, and the action expires after at most five minutes. Open the chat for groups, attachments, timed texts and other unavailable replies. If delivery is unconfirmed, check the chat before sending again.

## Test status

Automated Android tests cannot confirm behaviour on a physical phone or every network. Test calls on both phones before relying on them. The service has not had an independent security audit. The Matrix homeserver can see group membership.
