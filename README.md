# Vellivex experimental suite

Open-source phone privacy tools, with an experimental small beta before a wider launch.

**Status: early evaluation software, not independently audited. Do not use sensitive data.**

## Vellivex Messenger for Android

**Alpha 45 starts with an empty inbox.** Old test chats, folders, drafts and scheduled messages disappear from the app on upgrade. Your account stays signed in. Server records, backups and other devices can still hold copies.

**[Download Vellivex Messenger Alpha 45 APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha45/Vellivex-Messenger-0.1.0-alpha45-universal.apk)** · [Scan the QR code or read the setup guide](https://www.vellivex.com/blog/messenger-alpha45-android-download)

Update both phones before starting a new conversation. The signed test build supports 64-bit ARM and x86 Android devices running Android 8 or later. Choose **Update** over Alpha 44. Stop if Android asks you to uninstall the app or clear storage. Use fictional messages for testing.

### Try Protected chats

1. Use one signed-in phone per account. Start and verify a new direct chat.
2. On each phone, open the inbox menu, choose **Protected chats**, select the contact, tap **Send pairing request** and refresh.
3. Compare all 60 digits in person or over a separate trusted channel. Stop if any digit differs. If every digit matches, confirm on both phones. Refresh, tap **Finish pairing** where offered and refresh the other phone.
4. Send a test text inside **Protected chats**. Tap **Refresh** on the receiving phone, read it and reply.

Only texts sent from this screen use the additional experimental hybrid post-quantum session. Ordinary chats, attachments and calls keep their existing encryption. Protected sessions stay on the phone and are excluded from backups. Protected texts are shown for up to a day. A shorter timer takes precedence. Changing devices or signing out can interrupt pairing.

**Protected groups** send separate copies to up to 99 paired contacts. Pair everyone first. Choose **Check all chats**, then **New protected group**. Each member receives the list of IDs. Delivery can be partial. To see replies, check all chats while a message from the creator is still available.

**Private list** sends separate timed texts to 2–99 verified contacts. Replies return to each direct chat. **Private groups** allow replies to everyone through standard encrypted direct chats. These modes are separate from Protected chats. The service sees connections and timing and may infer group membership. It sees membership directly for ordinary group rooms.

### Check messages and backups

- **Note to Self** should open one new encrypted conversation after the upgrade. Try a short note, return to Messages and reopen the same conversation.
- **Contact checks** can warn you about changes to verified identities. Compare the current code independently. The app has no independent key directory or independent security audit.
- **Delivery confirmations** start off. Enabling them takes account of the latest incoming event already visible in the chat. Unseen messages can arrive late. Read receipts and file confirmations have separate controls.
- **Timers** apply to supported texts and files on updated phones. Earlier deadlines win. Saved files and backups can outlast a timer.
- **Chat backups** can combine up to three compatible files with an existing local archive. Use **Your profile → Chat backups → Files → Check or restore backups**. Restored copies are read-only. Check the oldest and newest entries before removing any original backups.

### Test calls and contact links

Use **Username and invite link** in your profile to share a contact link. Anyone who saved your Vellivex ID can keep it even if you replace the link. Choose **Check background delivery** in your profile if the phone misses calls.

Direct calls can reveal your IP address to the other caller. To use the Stockholm relay, turn on **Calls → Call settings → Always relay private calls** on both phones. The relay sees your IP address. Relay-only calls need a working relay. All testers share the existing 1 GiB in both directions through 31 January 2027 at the latest.

Ordinary calls support up to three people. The separate conference trial has one room for up to 20 verified participants, including the host. Each person must join. It shares 512 MiB for media and local control traffic and ends by 23:49 UK time on 31 January 2027. Either allowance can run out early. Conference capacity was tested in isolation. Physical phone checks remain outstanding.

Drag your preview or tap it to move it. Minimising it leaves the camera on. Choose **Camera off** to stop sharing video. **Use less data for video** requests a smaller picture and fewer frames.

[Exact Alpha 45 source and licences](https://github.com/Vellivex/v-security-suite/tree/291294a524000cbe9ba287fc039db23077e6c623/apps/messenger) · [Detailed Android tests](https://github.com/Vellivex/v-security-suite/blob/291294a524000cbe9ba287fc039db23077e6c623/apps/messenger/docs/alpha45-android.md) · [Release notes](https://github.com/Vellivex/v-security-suite/releases/tag/messenger-v0.1.0-alpha45)

**APK SHA-256** `98cebfde1fb8277ef3e3c360c639fb9c5fbf4c3f58d70a8824262a2c09e7852a`

Previous release · [Download Vellivex Messenger Alpha 44 APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha44/Vellivex-Messenger-0.1.0-alpha44-universal.apk) · [Alpha 44 release notes](https://www.vellivex.com/blog/messenger-alpha44-android-download)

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
