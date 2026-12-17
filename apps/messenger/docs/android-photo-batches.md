# Sending several photos on Android

In an open chat, tap **Attach** and **Choose multiple photos**. Select up to ten images in the Android picker. The phone prepares still JPEGs for review. Tap each thumbnail to add its own caption. You can change the order or remove a photo. Check the chat name, tap **Send**, then confirm with **Send now**. Keep the chat open during delivery.

Each photo becomes a separate encrypted message. The app stops after the first unconfirmed send. It removes confirmed photos from the remaining selection. If a connection fails after the service receives a message, the sender may miss its acknowledgement. Check the chat before resending an uncertain photo. Leaving the app discards the review and stops later uploads. A message already sent can still arrive.

To send the whole selection as individually view-once photos, leave all captions empty and select **View each photo once**. This option is unavailable in Note to Self. The usual online opening limits apply. Recipients can capture a copy.

## Formats and limits

- Select still photos up to 12 MiB each. For motion, use the separate GIF or video control. A batch converts each image to a single frame and replaces transparency with white.
- Each prepared image is at most 1,600 pixels on its longest edge and 1 MiB. The app applies orientation and removes the original filename and embedded location tags. Anything visible in the picture or written in a caption remains visible.
- Each caption accepts up to 1,024 UTF-8 bytes. The selection stays in memory. The app requests no new gallery permission and keeps no persistent picker grants for this action.

## Checks for a test installation

1. With synthetic photos and App Lock on, choose several photos while broad gallery access is denied. Confirm they appear only after unlock in the original chat. Cancel review and check that nothing was sent.
2. Change the order, caption two photos, remove a third, and confirm. Check the order, individual captions, orientation and absence of original GPS tags on the receiving test phone.
3. Try an unreadable photo, an oversized source and an oversized selection from a document picker. Check that the app sends nothing and requests a fresh selection.
4. In a verified test group, change membership before confirming and again during upload. Check that a stale review cannot send to the changed group. Pause the activity during a transfer and check that later photos stay unsent.
5. Interrupt connectivity after the first acknowledged photo. Confirm that the first photo has left the review. Repeat with view once and check each photo opens independently.
