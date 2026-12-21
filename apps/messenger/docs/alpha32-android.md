# Vellivex Messenger Alpha 32 for Android

Alpha 32 is for testing. Use fictional messages. Keep a separate backup and your recovery key before updating. Install on both phones and choose **Update**. Stop if Android asks you to uninstall or clear storage.

## Calls between two phones

Start on the same Wi-Fi. Call from the first phone, answer on the other and check that you can hear each other. Swap roles. Repeat while a screen is asleep, then try a video call using **Answer without camera**. That camera stays off for the whole call.

An answering phone that loses incoming audio can ask the caller to try to reconnect. It needs working call controls and evidence that the audio has stopped. The two phones check the interruption again before the caller retries. Call setup and recovery share a single retry. Keep speaking for up to 25 seconds after a network change. Confirm any microphone mute and camera choice survive. The new check needs Alpha 32 on both phones. It cannot restore a route that neither network permits.

Direct calls can expose your IP address to the other person. **Help connect across networks** enables Cloudflare address discovery. **Always relay private calls** requires a working relay. Live calling supports up to three people. Twenty-person calling is still isolated for testing.

## Organise conversations

In **Messages**, choose **New folder**. Give it a name and choose **Direct chats**, **Group chats**, or both to include matching conversations automatically. Tick or untick an individual conversation to override this rule. **Reset** makes the conversation follow the rule again.

Select a folder and choose **Edit folder** to change its name, move it earlier or later, or remove it. Removing a folder keeps your conversations. Archived chats and unaccepted invitations stay out of your folders. The settings live on this phone.

## Change a scheduled time

Open **Scheduled messages** and choose **Reschedule** next to a pending text. Confirm the conversation and message, set a future local time and choose **Save new time**. The original time stays active until you save. Reopen the list to check the time. You can change a pending time offline. The phone needs a connection to send, and Android may delay delivery.

A change of recipients, verification or timer can put a message on hold. Check the conversation before cancelling and scheduling a replacement. If a delivery is unconfirmed, check whether it arrived before sending again.

## Check the gallery

Open the attachment gallery, choose a test GIF, then dismiss the review. Repeat with photos and try closing the picker while previews load. The gallery uses a bounded page of up to 18 previews and cancels outstanding thumbnail requests on exit where Android supports it.

## Test limits

Try the update on stock Android and GrapheneOS. Check that the app remains enabled, opens from its icon after restarting and keeps the original chats and folders. Keep test accounts separate from sensitive conversations. Messenger uses Matrix and has not had an independent security audit. Group membership remains visible to the homeserver. A 100-member encrypted chat and a 20-client isolated media exercise test different features.
