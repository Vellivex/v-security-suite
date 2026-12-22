# Vellivex Messenger Alpha 36 for Android

This is a test update. Back up both phones and keep the recovery key somewhere safe. Open the signed APK on each phone and choose **Update**. Stop if Android asks to uninstall the app or clear storage. Use fictional conversations for testing.

## Test the call that rang but stalled

Open **Calls → Call settings** on both phones. For the temporary trial, turn on **Always relay private calls**. The relay sees each phone’s IP address and forwards encrypted traffic. With this setting enabled, calls stop if the relay is unavailable. Messenger will not silently try a direct connection. A settings check alone cannot confirm a working route.

1. From a verified chat, make a voice call on the same Wi-Fi. Answer on the other phone and speak in both directions.
2. Switch one screen off for a minute. Check the sound again. End the call and swap roles.
3. If mobile data is available, repeat with one phone off Wi-Fi. If setup stops, record the status shown on each phone and which person could hear the other. Keep IDs and recovery codes private.

Only a signed-in account on the configured service can request trial settings. The Stockholm trial uses one pinned server address and a single shared 1 GiB allowance across both directions. It ends by midnight UTC at the end of 31 December 2026 or sooner if that allowance runs out. Android also rejects the trial address after that date. The server may still offer settings while disconnected or after the allowance runs out.

Direct calls can reveal your IP address to the other participant. **Help connect across networks** allows Cloudflare to see it for network discovery. Neither option is required to use a relay-only call. The live group calling limit remains three people.

## Find a conversation

Use **Search → Messages** to look for a word or filename across up to 200 recent messages per verified conversation. Include archived chats when needed. Open a conversation to look further back. Disappearing messages, view-once media and restored copies stay out of cross-chat results.

Check your inbox after receiving a message, a disappearing text and a draft. Review a contact code before confirming it. A matching account ID on its own does not verify a contact’s keys.

## Share a favourite or a shorter video

Browse GIFs by category and save favourites. Preview before sending. Large video clips can be reduced on supported phones. Review the resulting size and sound before you send. Leave room for a temporary copy and keep the original. A clip that cannot fit the 12 MiB limit still needs trimming.

## Move your history

Choose **Move to another phone** in history settings. Create an encrypted backup and share the file with your own phone. The temporary sharing permission lasts up to ten minutes. Copies already saved by the receiving app can remain. Keep the backup code separate from the file.

On the new phone sign in to the same account, complete recovery, then choose **Check received backup**. Check the counts and restore. Verify your history on the new phone before erasing anything on the old one. You can also use installed document providers through Android’s file picker. The provider can see file metadata.

## Check for another test update

Open **App updates** in your profile. Manual checks contact GitHub. Optional automatic checks can run once a day while using Messenger. GitHub sees your IP address. Updates still need your approval in Android.

Real-phone behaviour, including GrapheneOS and background restrictions, needs separate testing. The service can see group membership. No independent security audit has been completed.
