# Messenger Alpha 44 for Android

Install over an existing alpha signed with the same certificate. Keep the existing app and its data in place. Make a recovery copy before testing.

## What to try

* In a verified conversation, open the menu and choose **Show restored messages here** after restoring a compatible encrypted archive. Unlock it, search older messages and jump between the oldest local copy and the latest live reply. Look for the read-only label. Verify a different chat separately. Hiding the copies closes access to them. A change of account, keys or membership can require a fresh review.
* In a verified group, set a personal timer for incoming text or attachments. Read-only members can set local timers too. For a reading timer, watch when the countdown starts and check that changing a setting cannot push an existing deadline back. Check the conversation, inbox preview, search and notifications. A local timer does not remove copies from another device or the original archive. Signing out removes local preferences. Single-opening messages are still limited to direct chats.
* Review the recipients before creating a group or adding a member. If a contact changes while the review is open, check them again. See [contact and group checks](alpha44-security.md) for how identity warnings work and what information is visible to the service.
* Under **Calls → Call settings**, turn on **Use less data for video** before a new call. The phone requests lower camera resolution and frame rate. Direct and three-way calls also request lower outgoing video bitrates where supported. The conference camera request depends on the bundled widget and WebView. Audio, incoming video and relay policy are unchanged. This setting cannot guarantee a data allowance.
* Try a one-to-one video call on both phones, rotate the screen, drag and minimise the self-view, restore it, mute, change cameras and hang up. Check that the remote video keeps playing and that the camera stops on hang-up.

## Trial limits

Signed-in accounts share a 1 GiB relay trial. One conference of up to 20 people has a separate 512 MiB allowance for media and local control traffic. The shared messaging tunnel also carries setup traffic outside that counter. The server sees callers' IP addresses. Both trials end by 31 December 2026 or sooner if the allowances run out. Keep relay-only enabled if sharing your network address with another caller is unacceptable. Calls requiring a relay cannot connect when it is unavailable.

This is a test release. The app uses Matrix messaging. It does not offer an independently verified key directory, server-hidden group membership or post-quantum messaging. It has not undergone an independent security audit.
