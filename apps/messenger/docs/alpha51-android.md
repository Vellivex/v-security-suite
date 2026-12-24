# Messenger Alpha 51 and Vellivex Keyboard Alpha 1

This Android test release is for fictional conversations on spare accounts. Install the Messenger update on both phones and on every member's phone before testing. Keep the existing installation when updating. Never test account closure on an account you want to keep.

## Screen privacy and navigation

The PIN screen shows the Vellivex mark below the entry field, including with the shuffled keypad. The inbox, conversation controls, Profile and Hardened settings adapt to narrower screens. All accounts have secure windows on the main and ringing screens. Android 12 and newer can also hide non-system overlays there. Android 13 and newer disable app preview screenshots. These protections cannot prevent external cameras, privileged device control, accessibility services reading exposed text or other apps retaining data already shared with them.

## Free Messenger

Messenger sets up a sealed mailbox through an encrypted conversation with a compatible contact. It uses a separate anonymous request for each recipient's encrypted message. Private groups use separate deliveries, so one member can receive a message before another. Check the chat's sealed delivery controls if a message is waiting. Open Messenger on the receiving phone if background delivery is paused. A missing, changed or unverified route can hold or block delivery. Review the contact and retry. There is no automatic downgrade to a less private route for a protected send.

Account setup, key and mailbox exchange, file uploads, group state, receipts and call signalling can still involve authenticated traffic. The service can observe destinations, connection addresses, sizes and timing. Self-notes and messages from older apps do not gain these protections. Mailboxes have capacity and retention limits. Optional public key registration leaves permanent hashes in the Vellivex-operated log. There is no independent witness yet. Check safety codes with the person through another trusted channel.

## Hardened tools

- Select voice options independently for voice notes, recorded videos, voice calls and video calls. Preview on a test recording first. Voice effects can leave identifying speech patterns.
- Check the final photo or video before sending. For calls and videos, cover the full image or select a fixed region. The mask does not track movement. Use an opaque cover or turn the camera off for sensitive scenes. Large conference rooms cannot apply the same effects. A protected call can be blocked when the selected protection is unavailable.
- Use V Cipher and an offline Vault to exchange encrypted QR messages. Protect the offline phone and verify the intended recipient before exchanging codes.
- Enable Secure Keyboard in Messenger for optional shuffled layouts. Shuffling can make repeated hand movements less informative. A camera, receiving app or compromised phone may still see text.
- Start fresh requires the ordinary app PIN, a warning and email confirmation. Closing the old account ends its access. Sign in separately with a new, unused email. Keeping the same email is unavailable. Selecting it explains the restriction without deleting the account.
- A configured emergency PIN requests immediate local erasure and queues account closure. It requires valid Hardened access at the time of entry. Once access expires, the PIN stops working. Offline checks use the last signed access period. Keep the app installed and reconnect to complete a pending closure. Copies on other devices, earlier backups, downloaded media and public log entries can remain.

## Optional standalone keyboard

Install Vellivex Keyboard separately and enable it in Android keyboard settings. Android's input method warning matters because a keyboard handles what you type. This APK requests no permissions. It cannot replace the device lock screen. See the [setup and removal instructions](../android/keyboard/README.md).

Use fictional conversations. Update every participant before testing automatic sealed delivery. Older contacts can leave messages waiting. The new Hardened options include voice effects, fixed camera masks and a shuffled keyboard. The separate offline keyboard is optional and free. Start fresh closes the old account and requires a different email. Emergency deletion requires active access and cannot erase everyone's copies. The key log has no independent witness. These experimental builds have not had an independent security audit.
