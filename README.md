# Vellivex experimental suite

Open-source phone privacy tools, with an experimental small beta before a wider launch.

**Status: early evaluation software, not independently audited. Do not use sensitive data.**

## Vellivex Messenger for Android

**[Download Vellivex Messenger Alpha 42 APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha42/Vellivex-Messenger-0.1.0-alpha42-universal.apk)**

Use a test account on a supported 64-bit phone running Android 8 or later. Back up your chats, keep the recovery key separately and choose **Update** on both phones. Stop if Android asks you to uninstall Messenger or clear its storage.

**Try a voice call.** In **Calls → Call settings**, switch on **Always relay private calls** on both phones. Place a voice call to a verified contact and check speech in each direction. Try turning off one screen for a minute and call back the other way. Physical phone tests, including GrapheneOS, are pending.

**If the call stays on Connecting**, check the line underneath on both phones. Alpha 42 can reuse a successful TCP route on the same network for up to ten minutes. It still requires the relay when you select relay-only calling. A successful **Test relay audio** checks generated sound on one phone. It cannot confirm that both people can hear each other.

**Settings and groups.** Settings, pop-ups and inbox menus use light labels on dark panels. Before creating a group, review the selected contact IDs. The server can see invitations and group membership.

**Check a contact.** For a direct conversation, Messenger checks previously compared keys and current verification before sending. Compare the first set of symbols with your contact independently. A changed key requires a fresh check.

**Find a restored message.** Open an eligible search result in the matching verified conversation. A restored copy stays separate from live messages.

**Search older messages.** From **Search → Messages**, check up to 1,000 available messages per verified chat on this phone. In a single verified conversation, request up to 500 earlier messages at a time. The search words stay on your phone.

**Check a transfer.** Review the backup totals and omissions before sharing a fresh encrypted history file. Keep its 64-character code separate. Compare the totals and check a few attachments on the new phone. Restored history remains read-only.

**Incoming attachments.** In a verified one-to-one chat, open **Timers for incoming messages → Incoming attachments**. The earlier deadline wins. This local limit is off until you choose a time and clears at sign-out.

**Timed documents.** Try a small unprotected PDF on Android 11 or later. The preview should close when the timer expires. Attachment deadlines still run from receipt by the server.

**After reading.** In a verified direct chat, open **Timers for incoming messages → After reading**. A new text starts a countdown when it comes into view. Earlier deadlines still apply. This setting is local to this phone. Signing out clears local timers and copies may remain on other devices.

The temporary Stockholm relay sees your IP address and forwards encrypted traffic. All signed-in testers share 1 GiB across both directions until it runs out or 31 December 2026 ends. Relay-only calls stop if the relay is unavailable. Direct calls can reveal your address to a contact. Optional network discovery shares your address with Cloudflare.

**Find a contact.** Open **Username and invite link** in your profile. An exact name or valid invitation lets another signed-in user see your Vellivex ID. Replacing a link invalidates the old link. Anyone who saved your ID can keep it. Verify each contact separately.

**Host a call.** Review both guests before approving a new three-person call group. The service sees membership and the group remains until you leave. Ordinary calls support up to three people.

**Stockholm conference trial.** In Calls, check call services first. A separate test room can hold up to 20 verified group members. The server sees IP addresses and group membership. Testers share 512 MiB of media and local control traffic in both directions. A full room may use this in a few minutes. The trial closes near that limit or by 23:49 UK time on 31 December 2026. A 20-person test passed in isolation. Conference calling on physical phones is still unverified.

Use **Check background delivery** in your profile to review Android restrictions. Choose **Hide notification details** in one chat to keep previews and quick replies off its alerts. [Read the Alpha 42 guide](https://github.com/Vellivex/v-security-suite/blob/d84c7177b2f143f9433d0923851e805f9a0c3407/apps/messenger/docs/alpha42-android.md).

**SHA-256** `18a42e7bc0fd0c27f60f651c6d746b790727bb1b11af23c931fcae340cd0d2be`

Previous release · [Download Vellivex Messenger Alpha 41 APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha41/Vellivex-Messenger-0.1.0-alpha41-universal.apk) · [Alpha 41 release notes](https://www.vellivex.com/blog/messenger-alpha41-android-download)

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
