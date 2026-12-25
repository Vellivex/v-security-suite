# Vellivex experimental suite

Open-source phone privacy tools, with an experimental small beta before a wider launch.

**Use fictional data. This test release still needs an independent security review.**

## Vellivex Messenger for Android

**[Download Vellivex Messenger Alpha 59 APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha59/Vellivex-Messenger-0.1.0-alpha59-universal.apk)**

**[Download Vellivex Keyboard Alpha 1 APK](https://github.com/Vellivex/v-security-suite/releases/download/keyboard-v0.1.0-alpha1/Vellivex-Keyboard-0.1.0-alpha1.apk)**

Use fictional conversations only. This test build has no independent security audit. Use one signed-in phone per account and update everyone to Alpha 59. You need Android 8 or later on ARM64 or x86-64.

Back up first and stay signed in. Choose Update over Alpha 58. Stop if Android asks you to uninstall Messenger or clear its data.

Your private groups from Alpha 46 or 47 still work. Their messages still pass through the creator’s phone. Start a new group for direct delivery. Previous posts stay in the earlier group while available. Review pre-Alpha 46 server-managed groups under **Older group memberships** in your profile. Earlier server records can remain.

### Review Android settings without repeated PIN prompts

Open **Your profile → Hardened tools → Device protection → VGuard** and scan. Choose **Review in Android**. After checking a setting, press **Back** for the next shortcut. Several suggestions may share one page. Messenger remains locked when App Lock is set. The checklist shows general setting names and progress only.

Choose **Unlock & return to VGuard** when finished. Unlock once and tap **Scan this phone** to check current settings. Private results clear on leaving, and the list closes after ten minutes, on phone lock or on loss of access. Opening a page alone does not fix an issue.

### Maximum Protection for Hardened

Set a regular PIN in **Your profile → App Lock**. With current Hardened access, open **Your profile → Hardened tools → Device protection → VGuard → Set up Maximum Protection**. Review the restrictions before confirming. Read the status above your inbox. Use **Review** to retry a paused check or turn the mode off with the regular PIN.

This optional mode limits sending to verified direct text and private notes. Direct calls require a relay. Group sending, attachments, rich previews, forwarding and scheduled backups are restricted. While unlocked, Messenger checks its existing server for other linked devices about every four minutes. An extra phone, a failed check, a stopped firewall or expired access can pause new messages and calls. A device list can be incomplete. Verify your contacts separately.

Choose apps to block separately in **App firewall**. Confirm the list carefully. Blocking may replace your current VPN and interrupt other apps. It covers only the selected apps in this Android profile. New apps can connect. Recheck after a restart or VPN interruption. On GrapheneOS also review each app's Network permission in system settings.

### Scan your phone with VGuard

With current paid or complimentary Hardened access, open **Your profile → Hardened tools → Device protection → VGuard**. Tap **Scan this phone**. The scan compares visible app IDs and signing records in this Android or GrapheneOS profile with known stalkerware indicators. It also checks sensitive permissions and the active connection.

After scanning, choose **Watch for changes** to review new sensitive access and changes to the current connection while VGuard stays open. Use **Check offline** to compare an exact hostname with the signed list without visiting the site. The temporary key check reports the protection Android provided for one test key.

Check for list updates manually, or opt into automatic checks on opening VGuard. Updates request the same [signed public reference](https://github.com/Vellivex/v-security-suite/blob/data/vguard-indicators/apps/messenger/docs/vguard-indicators.md) from GitHub, which can see your IP address. No result, app list, search or account data is included. The initial reference uses Echap data from 20 October 2026.

Start with **Review** and **Not checked**. A match may have an innocent explanation. If changing a setting might alert someone monitoring you, seek help from a separate trusted device first. A scan can miss spyware and cannot certify a device, another profile or a network. For a separate verification of boot integrity on supported Pixels, see [Auditor](https://attestation.app/about).

Scan results stay on this phone and clear when you leave the screen. Scanning does not start a VPN. The optional app firewall uses the VPN slot, can replace a running VPN and does not hide your public IP.

### Check who you are talking to

Open **Contact checks** to see who still needs review. A chat can be encrypted before you know who owns the keys. Use **Verify contact** and compare codes outside the chat. Scan the other phone’s QR code or open and compare all four lines. If a code changes unexpectedly, stop and ask the person in private. Saving a matching code is a separate step. An independent witness is still needed for the key log.

### Choose a route for a private call

A direct connection may show the other person your IP address. Select **Use relay for this call** on the call card before starting or answering. The relay sees your IP address. If the relay is unavailable, a relay-only call will fail. To cover quick answers from notifications, save the relay requirement under **Calls**. Calling has shared capacity limits.

### Try the screen and notification controls

If Android 15 or later reports Messenger visible in a recording, the app covers private screens and ends active calls. Stop recording, return to Messenger and unlock it if prompted. Try this only with made-up data. An absence of alerts cannot establish that a device is safe.

Messenger asks Android to keep message and Life notifications on this phone, which may affect smartwatches. Optional message previews expire within five minutes. Keep them turned off to avoid disclosing content to other apps with notification access. Clipboard cleanup depends on Android allowing access. No setting can guarantee anonymity or protect a compromised phone.

### Check your voice and camera before you call

Open a verified chat and choose voice or video. To preview an incoming call, unlock Messenger first. The preview stays on your phone. It won’t place or answer the call.

1. Choose **Preview voice effects** or **Preview voice and blur** in Hardened. Tap **Record 3 seconds**, put on headphones and choose **Play sample**. Switch effects and play the same sample again.
2. On video, choose **Full blur** and **Preview camera** to check the whole picture, including your background. You can also preview your usual voice or camera with a free account.
3. Tap **Use for this call**, then start, join or answer. Your usual settings stay the same. Cancel to discard the changes. Closing the preview discards the sample.

Test with a second phone. Check the first sound and picture and try reconnecting. Voices and surroundings may still be recognisable. Leave the camera off for sensitive scenes.

### Open Vellivex Life

Use **Vellivex Life** above the inbox or in its menu. Choose **Customise** to pick your dashboard sections. Hiding a section keeps the data on your phone.

Try a recipe in **My Day** with one ingredient per line. Leave a blank line before the instructions, then choose **Review shopping list**. Set a reminder, keep a diary, track goals or plan a birthday. Notifications need Android permission and can arrive late. Memories saves a reduced copy of a photo.

Use **Money** for budgets, expenses and shared costs. **Business** keeps customers, quotes, invoices, prices and appointments. Payment records cannot transfer money or confirm a payment. Keep another copy of anything important. Signing out or losing the phone can lose private entries. Exports and original photos can survive deletion.

### Try a shared plan or game

Open **Together** in a verified chat. Review who can read your list, event or challenge before sending. Shared activities are messages. Your chat timer and missing history can affect the results. **Game room** includes daily challenges, group tournaments and trophies. The app offers 23 games. Scores are self-reported.

Choose **Find & follow up** to look for questions or **Share carefully** to review personal details and remove tracking parameters from links. These on-device suggestions can miss things. Check the draft before sending.

### Read World Alerts

With Hardened, choose **Check sources now** or opt in to periodic checks. GOV.UK and UN News can see the timing and IP address of direct requests. A match can cover a past event or a policy discussion. Keep official emergency alerts on. The reader cannot confirm an attack or personal danger.

**Start fresh** with the same email remains disabled on the public service. Moving to a different address permanently closes the old account. Never practise on an account you need.

### Lock Messenger in one tap

Turn on App Lock in your profile. The Vellivex mark appears below the PIN field. Tap the padlock in Messages or a chat to hide your conversations, end active media and pause call and message alerts until you enter your regular PIN. Sync may continue. Under Hardened, open Lock & cover to set immediate relock. Some Android prompts can then interrupt a recording or file selection.

### Try a decoy PIN

With Hardened, set a separate PIN that opens read-only sample notes. Leaving the notes relocks Messenger. The decoy cannot open or erase real chats. Someone could recognise this feature. It stays set after expiry until you remove it or disable App Lock.

### Hold a message to read it

Switch on Hold to read in the privacy dashboard. Press and hold to reveal a supported message and release to hide it. Inbox and notification previews stay hidden and quick replies are disabled. Names, drafts and opened media can still be visible. This protection stays on until you turn it off.

### Review phone access

Open Check screen and phone access for Android shortcuts. Android 15 and newer may report whether Messenger is visible in a recording. Secure windows help against ordinary screenshots and screen recordings. These checks can miss spyware, privileged services and external cameras.

### Check what you share

Messenger removes embedded camera and location data from supported photos. Check filenames, backgrounds and reflections. Other files can retain metadata. Messenger tries to clear its own last clipboard copy after 30 seconds. Android can delay or block this, and other apps may have saved a copy.

### Change your voice

Choose Original, Lower, Higher, Deep or Bright separately for voice notes, recorded videos, voice calls and video calls. Preview recordings and check the result on a second phone. Your speech can still identify you.

### Follow a moving object

Blur or cover part of a photo. For clips, try face detection or select an area on the first frame to follow it. Direct and three-person calls can start with the entire picture covered. You can adjust the mask during the call. Larger conferences keep the selected effect and whole-picture blur. A mask can miss a face or follow a different object. Watch the whole export or turn the camera off for sensitive scenes.

### Test account controls safely

Only use a spare account. Using a different email with Start fresh permanently closes the old account and ends its access, including any complimentary upgrade. You need your regular PIN, confirmation and an email code. Sign in again with a different unused email. Reusing the same email is unavailable on the public service. The emergency PIN stops working when Hardened access expires. Keep Messenger installed and reconnect to finish a pending closure. Copies on other devices and in backups can remain.

### Verify a contact

Update every member for automatic sealed delivery. Older contacts can leave messages waiting. The service can see timing, addresses and destinations. Compare contact codes directly. Vellivex operates the key log without an independent witness. V Cipher can transfer encrypted QR frames to a separate offline phone.

### Try Vellivex Keyboard Alpha 1

The free standalone Android keyboard requests no permissions. Follow the setup screen and select Secure to shuffle the layout. A receiving app can still see typed text. It cannot replace the phone lock screen.

**[Download Vellivex Keyboard Alpha 1 APK](https://github.com/Vellivex/v-security-suite/releases/download/keyboard-v0.1.0-alpha1/Vellivex-Keyboard-0.1.0-alpha1.apk)**

Keyboard SHA-256 eb7c2ffced67961f3e30db4baaedacf310787a53196549e8486633bfc3cce62f

### Keep inbox choices on your phone

New pins, archived chats and manual read or unread marks stay on your phone by default until sign-out. Open Inbox privacy to sync future changes. Earlier synced choices stay on the server. Each chat has separate settings for typing and read receipts.

### Recognise a returning code

Your phone keeps up to eight previous fingerprints of the two account keys in encrypted storage. If an older code returns, check the accounts on both phones. Ask what changed and compare the entire code in person before accepting it. Either person changing keys can change the code.

### Review a group pause

If group members report conflicting keys or roles for the same membership revision, this phone pauses sharing and calls in that group. Check identities and roles with the creator. A later matching message alone cannot lift the pause. A member can cause a pause deliberately.

### What the server can see

The service can still identify senders during setup or when older apps send regular messages. It can also observe account connections, IP addresses, timing and approximate sizes. Phone checks depend on the evidence each phone receives. They cannot detect every inconsistent response and there is no independently audited key directory.

### Try a new private group

1. Invite two direct contacts through **New conversation → New group**. Each person reviews the invitation and decides whether to join. A group can include up to 100 people, counting the creator and pending invitations.
2. Each pair needs an accepted encrypted direct chat. Open Members and use Connect or Review chat to set up any missing conversations. Both people should open Messenger. Start with three phones. A group of 100 can require 4,950 direct chats.
3. Take the creator’s phone offline. Send a fictional message between the other phones and check it arrives. A pending delivery does not confirm receipt.
4. Use Reply or react in a new group, or type @ and choose a member to mark them in the conversation. For your next posts, tap Custom to choose five seconds to 28 days. The default is 28 days. Local history holds up to 250 posts per group and can discard older items sooner. People can save copies.

In Members, the creator can choose Group link and QR code. Anyone with the link can read the creator’s account ID. A contact can request an invitation through an encrypted direct chat. The creator reviews each request and the invitee decides whether to join.

In a new group, the creator can appoint admins. Admins can ask the creator’s phone to restrict or remove ordinary members. Wait for phones to acknowledge changes. Offline members may still send to the previous list. Removing someone cannot recall earlier copies. If the creator loses the local group record, you may need to start again.

### Encryption and history

New encrypted sessions use hybrid post-quantum setup through libsignal. Files and live media use symmetric encryption. Earlier messages keep their original protection.

In new groups of at least three, Members shows how many other phones have reported matching account keys and roles in eligible encrypted posts. Missing results are inconclusive. A match cannot establish someone’s identity. The optional key log has no independent witness yet. If you see a warning, pause and compare contact codes through another trusted channel.

The app pads short messages before encryption to reduce the precision of size information. The service still sees direct account connections, timing, IP addresses, approximate sizes and file requests. The call service sees active callers. These connections can reveal relationships even with no explicit group list.

After unlocking App Lock, restore a backup and choose Show in verified chats. To save the archive code on this phone, choose Remember in the inbox and confirm. Future App Lock unlocks can reopen eligible copies after account, contact and archive checks. Anyone who unlocks Messenger may see them. Choose Forget code to turn this off and keep your original code separately.

Restored messages remain labelled and read-only. A backup cannot restore private group membership, live encryption sessions or expired messages.

### Test voice and video

Update each phone to use the Stockholm relay after January. From February through 30 April 2027 the limits are 1 GiB a month for the relay and a separate 384 MiB a month for one conference room of up to 20 callers. Everyone shares these limits. Calls can stop earlier if the allowance or hosting credit runs out.

Keep Messenger open on an unlocked phone for group calls. Use a current Android System WebView and allow microphone access. Direct calls can reveal your IP address to the other caller. **Always relay private calls** requires an available relay.

Try a locked-screen answer, video in both directions and a switch from Wi-Fi to mobile data. Reopen Messenger after a restart. Physical phone testing, including GrapheneOS, and an independent security review remain outstanding. Keep codes, IDs and messages out of test reports.

[Android guide for Alpha 59](https://github.com/Vellivex/v-security-suite/blob/eb7afa62b77c8f154f93496a1613c93d12f6edb0/apps/messenger/docs/alpha59-android.md) · [Monitor the public key log](https://github.com/Vellivex/v-security-suite/blob/eb7afa62b77c8f154f93496a1613c93d12f6edb0/apps/messenger/docs/monitor.md) · [Exact source and licences](https://github.com/Vellivex/v-security-suite/tree/eb7afa62b77c8f154f93496a1613c93d12f6edb0/apps/messenger) · [Previous release, Alpha 58](https://github.com/Vellivex/v-security-suite/releases/tag/messenger-v0.1.0-alpha58)

**APK size** 155,583,049 bytes

**APK SHA-256** `6859411c0202a45e9916089db1e01c8f8714e971100af401cfa927cf80934cfd`

## Other tools

| Tool | Build | What it does | Current limit |
| --- | --- | --- | --- |
| VGuard | Android 0.1.4 candidate download; source checkout 0.1.3 | Local VPN discards selected apps' packets | Owner-reported phone testing; documented device validation and independent review outstanding; no always-on or lockdown |
| VVault | Browser 0.2.10 | Local passphrase-based message encryption using Web Crypto | No sender authentication, recovery or forward secrecy; independent crypto review outstanding |
| V Cipher | Browser 0.1.10 research | Offline identity, signed double-layer messages and numbered QR transfer | Two-phone camera/OS validation and independent review outstanding |
| VRelay | Browser 0.2.10 | Validate envelope structure, copy/save/share ciphertext | No hosted relay, QR transport or delivery confirmation in this release |

Vellivex is the main brand, with `vellivex.com` selected by the owner. VGuard, VVault, VRelay and V Cipher retain their product names. The website is live at https://www.vellivex.com. Domain and HTTPS status are tracked separately from app security evidence.

## Start with one small test

Use the [tester start page](https://www.vellivex.com/testing) with fictional text and a fresh test passphrase. Shared app access uses an email address and a verification code before hosted app entry. Local encryption passphrases and invitation fragments remain separate from that sign-in.

1. **VVault:** [encrypt and unlock a fictional message](https://www.vellivex.com/blog/test-local-message-encryption). Compare the recovered text, then check that a wrong passphrase fails without revealing plaintext.
2. **VRelay:** [check and transfer the encrypted package](https://www.vellivex.com/blog/transfer-ciphertext-without-sharing-the-passphrase). Copy or save it and unlock the copy in VVault. Never enter a passphrase in VRelay; a format check does not authenticate the sender.
3. **Report what happened:** use the [feedback form](https://www.vellivex.com/feedback?kind=test), record pass, fail or blocked, and include browser/OS versions, steps, expected result and actual result. Keep secrets, passphrases and personal traffic logs out of reports.

For source contributions, read [CONTRIBUTING.md](CONTRIBUTING.md). For private vulnerability details, use [SECURITY.md](SECURITY.md). Android enforcement, physical two-phone validation and independent security review remain incomplete.
## AI assistance

Vellivex has been developed with generative AI assistance, including code and documentation. AI-generated output forms part of this experimental project. This is not an independently reviewed security implementation: no independent security audit has been completed, and the outstanding validation limits above still apply. Use fictional, non-sensitive test data only.


## Source and licence

Original code is GPL-3.0-or-later. See LICENSE and NOTICE. Android SDK/JDK tools are not bundled. Signing keys, operational data and customer records are excluded.

## Run the automated checks

Requirements: Node.js 24+, Python 3, JDK 17+ for VGuard's host tests.

```sh
node --test tests/*.test.mjs
bash apps/vguard/tests/adversarial/run-adversarial-tests.sh
python3 apps/vguard/validation/UI-Logic-Checks.py
```

VGuard's native build instructions are in `apps/vguard/README.md`. The current candidate APK is available on the beta website. This checkout documents the 0.1.3 build; its earlier test report is in `releases/`.

The browser encryption core is `apps/vault/crypto.js`. The browser interfaces are rendered by `server/pages.js` and use `web/app.js`; VRelay deliberately never requests a passphrase.

## Build the website

The site runs as a self-contained Worker ESM. No application dependencies or third-party scripts are installed. A D1 binding named `DB` holds private feedback. A secret runtime `FEEDBACK_RATE_SECRET` (at least 32 random characters) is required; never put it in source. `drizzle/` contains the schema migration.

```sh
bash scripts/build.sh
node scripts/validate-artifact.mjs
```

Build packaging expects three exact [retained release inputs](docs/RETAINED-RELEASE-INPUTS.md), including the original `releases/VGuard-0.1.3-candidate.apk`. The build checks their pinned bytes before generating output. To run host tests or inspect browser code, these retained inputs are unnecessary. No private key is needed to inspect or test source; building a separately signed Android APK requires your own key.

The deployment identity lives in a checkout-local `.openai/hosting.json` and is excluded from the public source archive. To self-host, configure a Worker with its generated `dist/server/index.js`, D1 binding `DB`, and apply the migration. Future deployment tooling can replace the beta-specific packaging.

## Privacy and feedback

VVault/VRelay process message data in browser memory. Optional service-worker installation caches only public application assets, not message data. The feedback API is write-only for public visitors, validates input, binds SQL parameters and rate-limits by a daily HMAC-based network pseudonym using a secret runtime key. Reports should contain no secrets or personal data. There is no user-account system, subscription billing, public report listing or guaranteed deletion schedule.

## Release gates

See `docs/ACCEPTANCE.md`, `docs/TEST-RESULTS.md` and SECURITY.md. Automated successes do not imply actual phone enforcement or an independent audit. Unsigned VGuard payload reproduction is documented separately; byte-identical signed APK containers are not claimed.

## Security hardening 0.2.3 / VGuard 0.1.3

See `docs/ADVERSARIAL-REVIEW-2026-10-23.md`. The native candidate was rebuilt and signature-verified with the existing update identity; device runtime remains unverified. Browser sessions now clear on hide/exit/history restoration and idle expiry. Pending operations cannot repopulate a cleared/edited session. Crypto pages block app-initiated network connections; installed offline assets use release hashes and never substitute unverified network code. Signing files, native build output, feedback and runtime secrets are excluded from public source bundles.

New offline installations require verified app access. The service worker checks hosted sign-in before online tool navigation and never caches the sign-in screen. An online denial or failed check leaves saved files intact but does not open the cached tool. When the browser reports offline, a previously verified installation can still open its locally reverified files. Server revocation cannot be enforced offline, and older downloaded releases cannot be retroactively gated.

## Recovered two-phone QR project

V Cipher resumes the recovered Private Line prototype. Open `/apps/cipher` for its guide, `/apps/cipher/vault` for the offline role and `/apps/cipher/relay` for ciphertext/public-card transport. See `apps/cipher/README.md` and `docs/CIPHER-CONTINUATION-2026-10-23.md`. It is separate from the ordinary VVault/VRelay passphrase tools.

## Reviewed source packaging and native release checks

`source-archives.py` packages the exact paths in `scripts/source-manifest.json`. New source files need explicit manifest review; links, private/runtime file types and missing/unlisted paths stop the build. Keep signing/runtime data outside source directories. This policy prevents accidental inclusion; a reviewed text file can still contain sensitive content and must be inspected before adding it.

`python3 scripts/verify-vguard-release.py` verifies native source fingerprints and policy. Use `--require-apk` when validating a release checkout; SDK-backed signature checks remain a separate, explicit result. Matching source hashes are not a reproducible-build proof.

## Stronger key and offline-delivery controls

V Cipher makes restored and activated private session keys non-extractable. Fresh identity creation exports its encrypted backup before hardening the session keys; keep that original backup. Re-exporting an active/restored session is intentionally refused. VCVAULT2 backup format compatibility is retained. This does not stop compromised JavaScript using an unlocked key or prove secure memory erasure.

Offline releases pin both response bodies and canonical response headers, including MIME, network policy and isolation. Header-only cache modifications cannot relax those policies. The trusted origin and worker remain part of the trust boundary.

Run `node scripts/verify-vendor.mjs` to check retained QR source/runtime hashes and exact local transforms. Run `python3 scripts/verify-vguard-payload.py --sdk /absolute/path/to/android-sdk` to reproduce and compare all eight VGuard payload entries without signing. See `docs/VGUARD-PAYLOAD-REBUILD-2026-10-23.md` for the toolchain and scope.


## Remote mobile compatibility

Free Android Chrome testing found a valid-package failure caused by Object.hasOwn being unavailable. The browser tools now use portable strict parsing/UTF-16 checks, and feedback can generate secure UUIDs without crypto.randomUUID. Actual cryptographic regression tests run with the newer built-ins removed. See `docs/REMOTE-MOBILE-TESTING-2026-10-24.md` for the partial simulator/emulator results and remaining physical-device gates.

## Before the next mobile session

Reusable fictional packages and exact expected outcomes are in `tests/fixtures/mobile/`. Use `docs/MOBILE-SESSION-PLAN.md` for short sessions within the free provider cap. These are public test data, never a source of real passphrases. Local fixture verification and responsive layout checks do not complete physical-device acceptance.

## Interrupted Cipher file reads

Cipher checks its session token after file reading and before starting backup key import or transfer inspection. Locking, reconnecting or replacing a pending input retires its later work. Already-running native browser operations cannot be aborted. See `docs/INTERRUPTION-REVIEW-2026-10-24.md` for the reproduced cases and local recovery/QR integration check.
