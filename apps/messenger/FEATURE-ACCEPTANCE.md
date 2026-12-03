# Everyday and Hardened on Android

Everyday should cover the consumer WhatsApp experience. Hardened should add eleven working tools in Messenger. This checklist separates what testers received in Alpha16 from acceptance work for later releases. An implementation on a development branch does not establish availability on a user's phone.

## Everyday

| Capability | Alpha16 on the phone | What to verify before claiming parity |
| --- | --- | --- |
| Direct chats and message actions | Encrypted text, replies, reactions and delivery state | Edit and delete sent messages across devices, forward between chats, star and pin, select multiple, search older history, typing indicators and configurable read receipts |
| Media and attachments | Photos, short videos, locally picked GIFs, documents, audio, voice notes, captions and an in-chat viewer. Attachments are capped at 5 MiB and videos at one minute. | GIF and sticker discovery, camera capture and editing, stickers and packs, instant video messages, voice playback controls and transcripts, HD media and resumable large-file transfers up to 2 GB. Test cancel, retry and low storage |
| Calling | One-to-one voice and video from a verified conversation | Ring, answer and decline with the device locked or the app in the background. Test missed calls, audio routes and interruptions on two phones on separate networks. Three-person group calls exist in the Alpha17 pilot. The next benchmarks include 32 participants, call links, guest admission, screen sharing and switching devices |
| Groups and communities | Invite-only groups with up to 32 people, verified invitations, membership and leave controls | Large groups up to 1,024, administrator roles and moderation, mentions, invitation links and approvals, announcements, polls, events, reminders and Communities |
| Contacts and chat organisation | Vellivex IDs, invitation links and QR codes, chat list and per-chat mute | Optional contact discovery, contact cards, live location with expiry, favourites, folders or lists, archive, pinned chats, unread filters, drafts, themes and wallpapers |
| Updates and broadcasting | No Status, Channels or broadcast-list experience in the shipped client | Status publishing with audience controls and expiry, reactions and replies, one-to-many broadcasts, channel creation, following, updates, reporting and moderation |
| Privacy and preferences | Verified encrypted conversations, PIN or biometric App Lock, optional emergency deletion, notification previews and media preferences | Granular block/report, last-seen and online visibility, per-chat lock, disappearing messages and view-once media, attachment and download controls, accessible call and notification preferences |
| Account and continuity | Email-code sign-in and Matrix encryption-key recovery | Encrypted chat and media backup/restore, account migration, transfer between phones, linked devices, multi-account switching, storage management and desktop/web access. Exercise revocation and restore with an old and a new device |
| WhatsApp additions and availability | The comparison covers the Android consumer experience | Review the platform, region and release for new functions such as AI assistance and account passkeys. Record each adopted feature and release evidence before advertising a match. Business APIs, public telephone service and Android-to-iOS compatibility are separate implementation tracks |
| Off-grid Vellivex feature | Direct, temporary Wi-Fi Direct text between two nearby phones while both Nearby screens stay open | Test pairing, range, refusal, reconnection and data clearing with mobile data and internet Wi-Fi off. Alpha17 adds opt-in limited-hop forwarding for sealed V Cipher packages. Delivery depends on a nearby willing peer |

The comparative limits and feature descriptions use Meta's [groups and sharing announcement](https://about.fb.com/news/2022/04/our-vision-for-communities-on-whatsapp/), [2026 group updates](https://about.fb.com/news/2026/08/were-upgrading-your-whatsapp-group-chats/), [calling updates](https://about.fb.com/news/2026/07/whatsapp-web-calling-new-features/), [Chat Filters](https://about.fb.com/news/2024/04/whatsapp-chat-filters/), [Channels](https://about.fb.com/news/2023/09/whatsapp-channels-heres-everything-you-need-to-know/), [privacy controls](https://about.fb.com/news/2023/06/new-whatsapp-privacy-features-silence-unknown-callers-and-privacy-checkup/) and [account and storage features](https://about.fb.com/news/2026/03/whatsapp-new-features-simplify-storage-switch-accounts/). Review the [release feed](https://about.fb.com/news/category/technologies/whatsapp/) when updating this comparison.

The attachment picker now has a Messenger gallery for device photos, videos and GIFs and an in-app browser for folders the user has granted. Android handles the initial permission or folder grant. Confirm that subsequent selection stays in the unlocked conversation and that leaving Messenger still locks it.

The Android candidate adds editing and deleting a sender’s own messages, searching the loaded conversation, encrypted single- and multiple-choice group polls, one-time location sharing with a preview, pinned and archived chats, and opt-in incoming call alerts. Polls support changing and withdrawing votes and showing voter names. Live location tracking remains open. Call alerts depend on Android notifications and background sync. Confirm actual ringing on a locked Pixel and delivery of edits, deletions and votes to a second phone before describing them as released.

## Hardened

Alpha16 runs the V Cipher relay inside Messenger and opens web destinations for the companion tools. The following tests define in-app acceptance for each family. Starting and completing the task must keep Messenger as the owning Android app. Android's own permission and file-selection dialogs are expected.

| Tool | Existing implementation and dependency | Action to complete inside Messenger |
| --- | --- | --- |
| V Cipher | Native connected relay plus a separate offline Vault role | Import a public card, transfer a sealed message through chat and QR, and open it on the other offline phone. Keep Vault private keys on that phone |
| VVault | Local passphrase-based text encryption | Encrypt sample text, copy the envelope, decrypt it, reject the wrong passphrase and clear plaintext on lock |
| VRelay | VVault package validation and transfer | Import an existing envelope, reject a malformed file and transfer the validated ciphertext to another app or Messenger chat by explicit user action |
| VGuard | Android VPN service that discards traffic from selected apps | Choose an app, accept Android's VPN consent, verify that app loses connectivity and another keeps it, then stop and verify connectivity returns |
| VMail | Disposable inbox backed by a mail service | Create an inbox, receive and read a test message, then delete or expire it |
| VNumber | Live feeds of publicly shared SMS inboxes | Pick a provider, country and number, read a public message and handle an unavailable feed. Individual users do not own these numbers |
| Vellivex Call | Internet audio, microphone and hosted audio transport | Establish a test call, explicitly enable the microphone, hear the peer, try a voice preset and hang up. Telephone-network calling requires separate provider service |
| VPhone | Local contacts and unsent drafts, using device storage | Create a contact and draft, reopen them within the same account and clear them. Network SMS and number provisioning require a provider |
| VDecoy | Local voice recording/import, voice playback and downloaded model assets | Import a synthetic WAV, grant or refuse the microphone, preview and generate a sample, save and erase it. Test model download failure and low storage |
| VKey | Two-party private chat with invitation, approval and fingerprint verification | Create or accept an invite, compare fingerprints, exchange text using the private keyboard and end the room |
| VPhone Private | Temporary verified live room | Create or join a private room, approve a peer, verify both sides, exchange a message, disconnect and clear session state |

The newer Android source provides Messenger panels for VVault, VRelay and VGuard alongside the native V Cipher relay. Hosted tools run in a Messenger-owned Android System WebView with an account-specific profile. This path needs a WebView version with profile support, network access for hosted functions and the existing web sign-in. The offline V Cipher Vault stays on the separate device. Full acceptance includes completing each row on the signed build.

For each tool, verify the signed-in Messenger account and Hardened access, Android Back, App Lock, sign-out, switching accounts, access expiry and emergency deletion. Test the output of a real action. A menu tap or a rendered sign-in page only proves navigation. Hosted tools currently have their own first-party email-code access. Shared entitlement and automatic sign-in require a verified account binding. Provider credentials and Matrix access tokens stay out of webpages.

The [tool-route registry](../../server/app-access/registry.mjs) and [hosted sign-in design](../../server/app-access/IMPLEMENTATION.md) describe existing access. Test the tools against their [browser checks](../../scripts), the [VGuard Android checks](../vguard/device-qa/README.md) and the [two-phone Cipher design](../cipher/README.md).

## Running costs and release

Everyday remains free to users. Existing complimentary Hardened accounts retain access. The intended new subscription is £4.99 per month with checkout still disabled in the pilot. Hosting, authenticated email, large-file retention, media relay capacity and paid telephone or SMS service have separate operating dependencies. Keep paid provider operations off under the current zero-spend instruction. Measure real traffic and storage against available quotas before enabling higher limits.

Record the APK version, tested devices, Android versions, result and outstanding limitations for each completed capability. Verify the signed in-place upgrade from the version testers already use. Keep group calls, new account billing and provider-backed actions labelled by their deployed state.
