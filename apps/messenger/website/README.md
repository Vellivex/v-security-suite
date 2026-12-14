# Alpha09 guide for invited testers

The v44 patch updates the Messenger download button on the homepage and the Android setup guide in the deployed v44 `phone-shop.mjs` module. It explains how to request a test invitation and retains the recovery-history warning. The Alpha08 and Alpha09 download handlers stay in the existing module.

Two test accounts used the signed Alpha09 APK on two Android 15 emulators. Both completed production email sign-in, recovery setup and mutual verification. Both received messages before restarting, retained their contact verification and earlier messages, received new messages from the peer after restarting, and signed out. The physical Pixel 7 result covers launch to the sign-in screen. Messaging between physical phones, background delivery, upgrades preserving an active session, GrapheneOS behavior and independent security review require separate evidence. [Paired emulator run](https://github.com/Vellivex/v-security-suite/actions/runs/45835870947/attempts/2)

## Apply to the matching website module

The website is assembled from multiple modules. Select the patch for the exact serving copy of `phone-shop.mjs`.

| Starting module | SHA-256 | Patch |
| --- | --- | --- |
| Website v44, before linking Alpha09 | `6c4ce0cd22dbbe83c54613cc0f736e9bd38089e219b1d8218a6228f2e8e0d1cb` | `v44-invite-only-alpha09.patch` |
| Website v45, after linking Alpha09 | `b8aa1d4940f229750aff3800178d7505f2dfb8e74a7c556f178643768258d946` | `v45-alpha09-tester-wording.patch` |

Use one patch. From a private copy of the serving module set, set `SOURCE_SHA256` to the matching digest and `PATCH_PATH` to the absolute path of that patch.

```shell
printf '%s  %s\n' "$SOURCE_SHA256" phone-shop.mjs | sha256sum -c -
git apply --check "$PATCH_PATH"
git apply "$PATCH_PATH"
printf '%s  %s\n' f49ef3acf80a996d08f36db91ee819f8c3f439e2e7fabc875f7502d9a4203ec4 phone-shop.mjs | sha256sum -c -
```

If the source digest differs, compare the current deployment before applying the guide changes. Publish through the existing website deployment process, which preserves the other modules, bindings and runtime settings.

The candidate passed 562 repository host tests. The website wrapper served both complete signed APKs with the expected checksums and handled HEAD and byte-range requests. The offline comparison also covered the guide and homepage for invited testers, 18 responses from existing routes, and the unavailable-download fallback.

## Vellivex contact invitations

Apply `v46-first-party-invites.patch` to the v46 website module with SHA-256 `f49ef3acf80a996d08f36db91ee819f8c3f439e2e7fabc875f7502d9a4203ec4`. The resulting module SHA-256 is `eff9e0c3844ca5672f4657bcf9ef59c0caf567ce8d86d1da3195fd7ab9ff70a7`. Reverse the same patch to recover the original bytes.

On `www.vellivex.com`, the website serves Android's app association at `/.well-known/assetlinks.json`. The fingerprint is the SHA-256 of the retained alpha signing certificate verified on the signed universal Alpha09 APK. New clients claim the exact `/invite` path. The browser fallback reads the public contact ID from the URL fragment and lets the recipient copy it into Vellivex. The setup guide also covers existing Alpha09 QR codes and shared links.

## Android browser invitation fallback

| Starting module | Patch | Resulting SHA-256 |
| --- | --- | --- |
| v47 invitation page, SHA-256 `eff9e0c3844ca5672f4657bcf9ef59c0caf567ce8d86d1da3195fd7ab9ff70a7` | `v47-pinned-alpha10-download.patch` | `a6eaf8bffd6a03cdf9fe322246b7369b7794c2d04516750e17bdaef30733cf57` |
| v48 pinned Alpha10 download, SHA-256 `a6eaf8bffd6a03cdf9fe322246b7369b7794c2d04516750e17bdaef30733cf57` | `v48-open-in-vellivex.patch` | `f32d4242afb97710d99d99f5c7d99e682be7e44c5d805d0f879c984eca829484` |

The download patch adds the signed Alpha10 object at `/downloads/Vellivex-Messenger-0.1.0-alpha10-universal.apk`. Its full-file SHA-256 is `c994d9243e2c9b9e4ffaade600096682991e16ce27f9e9648e5181f96ad52c65` and its size is 111,798,288 bytes.

On Android, the invitation page offers **Open in Vellivex** for a valid contact. Its intent names the alpha app package and the canonical Vellivex HTTPS invitation. When Chrome falls back to the browser, `/invite/manual` lets the recipient copy the contact ID or open the Vellivex setup guide. Both pages keep the contact in the URL fragment. The manual page contains no further app-launch action. [Android intents in Chrome](https://developer.chrome.com/docs/android/intents)

To roll back, run `git apply --reverse --check` and `git apply --reverse` with the same patch path, then check the resulting module against its starting digest in the table.

## Alpha10 tester guide

`v50-alpha10-guide.patch` switches the homepage and setup guide from Alpha09 to Alpha10. Applying it to the v50 module above produces SHA-256 `74c0ff6b43bf665ed10adeb8754913699901fdfdc0618e0e91fecd67e0f308dd`. Applying it in reverse restores the v50 module.

On Android 15, a touchscreen tap on **Open in Vellivex** in Chrome launched the original-signed Alpha10 app at sign-in both after a fresh install and after updating from Alpha09. The browser page showed the contact ID and Vellivex setup link with the app absent. The guide explains how to use the browser fallback and how to handle older QR codes. Earlier Alpha09 two-emulator messaging results are identified separately. [Android acceptance](https://github.com/Vellivex/v-security-suite/actions/runs/45876515251/job/140104846704)

The offline check below requires both website modules, the directory of production modules containing `app-access-entry.mjs`, and the signed Alpha10 APK. It verifies the complete signed bytes and a byte range against both website wrappers, checks 24 other responses, and checks the new download and release instructions.

```shell
node apps/messenger/website/verify-alpha10-release.mjs "$V50_MODULE" "$V51_MODULE" "$MODULES_DIR" "$SIGNED_ALPHA10_APK"
```

## Alpha11 notification update

The standalone download patch adds the signed universal Alpha11 APK. The guide patch makes it the download on the homepage and Android setup page and adds the per-phone notification instructions.

| Change | Starting module SHA-256 | Resulting module SHA-256 |
| --- | --- | --- |
| `alpha11-pinned-download.patch` | `74c0ff6b43bf665ed10adeb8754913699901fdfdc0618e0e91fecd67e0f308dd` | `bd207e081520a3722f0d05ed9b1a270f067dbbcb431057960cf9558789d1c257` |
| `alpha11-download-guide.patch` | `bd207e081520a3722f0d05ed9b1a270f067dbbcb431057960cf9558789d1c257` | `12f56b92ea0ab9bdad849a78cafa984808d6cab1a749b313ad82b439e991564a` |

The signed installer contains 111,798,288 bytes and has SHA-256 `a43380c4585ab189544ce3109e9b869791371dcedac8a782bbacd51e78abc28b`. Its download route checks the object version, ETag, size and checksum before serving it. [Alpha11 installer](https://www.vellivex.com/downloads/Vellivex-Messenger-0.1.0-alpha11-universal.apk)

The tests on two Android 15 emulators recorded generic message notifications in both directions, including on a PIN-locked screen. Tapping a notification in Android’s notification shade opened Vellivex. The tests used the Alpha11 production application source with a test signature. [Android notification tests](https://github.com/Vellivex/v-security-suite/actions/runs/45886017741/job/140136783202)

Run `git apply --check` and `git apply` with each patch path, starting from the module digest in the table. To roll back the guide, apply its patch with `--reverse` and check for the standalone digest. To restore the original module, reverse the standalone patch next.

The release verifier checks the actual signed APK, and the previous signed Alpha10, two byte ranges, download eligibility, previous links and installation instructions.

```shell
node apps/messenger/website/verify-alpha11-release.mjs "$V51_MODULE" "$STANDALONE_MODULE" "$PROMOTED_MODULE" "$MODULES_DIR" "$SIGNED_ALPHA11_APK" "$SIGNED_ALPHA10_APK"
```

## Alpha12 installer and App Lock

Website v56 added the standalone Alpha12 installer. Version 57 updated the homepage and Messenger setup guide. The setup guide covers in-place upgrades, optional six-digit PIN setup, biometric unlock and background notification settings. The private bucket stores the original-signed universal APK, 112,792,558 bytes with SHA-256 `18934bfb8b41c6a08fadde176811963a4b0ac923fed062db60d92eecc0f77d69`. A clean download from each deployment matched the signed file. The Alpha11 download remains available. [Official installer](https://www.vellivex.com/downloads/Vellivex-Messenger-0.1.0-alpha12-universal.apk) · [Signed Android 15 upgrade and clean-install test](https://github.com/Vellivex/v-security-suite/actions/runs/47101727796)

| Reviewed change to phone-shop.mjs | Starting SHA-256 | Resulting SHA-256 |
| --- | --- | --- |
| `alpha12-pinned-download.patch` | `12f56b92ea0ab9bdad849a78cafa984808d6cab1a749b313ad82b439e991564a` | `036354acaf76c6230aedc100cd1f0ad3f0f94d6b54f8bfa36412058ba0ae1015` |
| `alpha12-download-guide.patch` | `036354acaf76c6230aedc100cd1f0ad3f0f94d6b54f8bfa36412058ba0ae1015` | `7427455e55bb048997bec85b41b30f49bb2aee6453a8675ad13a37302a128ac6` |

For rollback, reverse the guide patch to recover v56, then reverse the download patch to recover the v55 module. The deployed site retained its other fourteen modules and nine bindings.

## Alpha13 installer and private groups

Website v58 added the standalone Alpha13 installer. Website v59 made it the homepage and setup guide download. The guide covers creating an invite-only group from verified contacts, accepting an invitation, and seeing the membership before sending a message. The server can see the group name and membership. Messages use end-to-end encryption.

The original-signed APK contains 112,841,710 bytes and has SHA-256 `12676335f3440f65322f87a09bd886b069aac5d5797b707f2521dd35e028fa33`. Independent full downloads matched this digest at both stages. Two versioned byte ranges also matched. A stock Android 15 emulator updated the official Alpha12 installation to Alpha13 and verified a fresh install. [Official installer](https://www.vellivex.com/downloads/Vellivex-Messenger-0.1.0-alpha13-universal.apk) · [Signed upgrade and clean install](https://github.com/Vellivex/v-security-suite/actions/runs/47108268919)

| Reviewed change to phone-shop.mjs | Starting SHA-256 | Resulting SHA-256 |
| --- | --- | --- |
| `alpha13-pinned-download.patch` | `7427455e55bb048997bec85b41b30f49bb2aee6453a8675ad13a37302a128ac6` | `ea3dc3700754495a4d1d26366cfcda5c82a2a71bf8790e3906aff421dba24975` |
| `alpha13-download-guide.patch` | `ea3dc3700754495a4d1d26366cfcda5c82a2a71bf8790e3906aff421dba24975` | `38784ce289c2342c9f73b10a56d27611566ca9f3cacafd19ba8bd7f077339496` |

Reverse the guide patch to recover the v58 module. Reverse the download patch to recover v57. Both reverse operations reproduce the recorded hashes. Production readback covered all fifteen modules and nine bindings.

## Alpha14 installer and emergency deletion

Website v60 introduced the versioned installer. Website v61 updated the homepage and Messenger setup guide. The guide describes the opt-in emergency PIN and its immediate effect on this phone, retrying an account-closure request when a connection returns, Android’s uninstall confirmation and the limits on removing other copies. [Alpha14 source](https://github.com/Vellivex/v-security-suite/pull/77)

The original-signed APK contains 113,264,430 bytes and has SHA-256 `5cb07e4a4b6c01ec5a44fdc7a9f0a7ade7ab3006d084efb59adb18ee6fb9558b`. Full downloads and byte-range checks matched the signed artifact. The original-signed Alpha13 to Alpha14 upgrade passed separately on a private Android 15 emulator. [Official APK](https://www.vellivex.com/downloads/Vellivex-Messenger-0.1.0-alpha14-universal.apk) · [Product CI](https://github.com/Vellivex/v-security-suite/actions/runs/47124859698) · [Emergency deletion Android test](https://github.com/Vellivex/v-security-suite/actions/runs/47124877277)

| Reviewed change to phone-shop.mjs | Starting SHA-256 | Resulting SHA-256 |
| --- | --- | --- |
| `alpha14-pinned-download.patch` | `38784ce289c2342c9f73b10a56d27611566ca9f3cacafd19ba8bd7f077339496` | `e5f46eca527e4ddc0214820fb207d56633d40e53efe4a609a290e6a52a6a2182` |
| `alpha14-download-guide.patch` | `e5f46eca527e4ddc0214820fb207d56633d40e53efe4a609a290e6a52a6a2182` | `9a001b1d09b158e04d54e09310bf9dac6709bc7d27b74153721a84cf36fb755a` |

Reverse the guide patch to recover the standalone route, then reverse the download patch to recover the preceding release. Both reverse operations reproduce the recorded module hashes.

## Alpha22 public Android download

The [Vellivex release page](https://www.vellivex.com/blog/messenger-alpha22-android-download) contains a QR code for the [official signed APK](https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha22/Vellivex-Messenger-0.1.0-alpha22-universal.apk). It contains 128,207,918 bytes and has SHA-256 `7eac4d18b42ee43f0d750a93c235f555d95a31886e083e45d22d80386f6d17de`. The [Android 15 upgrade check](https://github.com/Vellivex/v-security-suite/actions/runs/49346415551) installed the public Alpha14, applied Alpha22 in place and started the updated app.

`alpha22-public-download.patch` updates the homepage and Android setup guide in the Alpha14 production module. It points both download buttons at the verified release, updates the checksum and identifies the Hardened entitlement on the emergency PIN instructions. Apply the patch to the current production module after checking its context, preserving the other modules and bindings from that deployment. Reverse the same patch to restore the previous guide.
