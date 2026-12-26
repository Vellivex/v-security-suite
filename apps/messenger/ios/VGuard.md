# VGuard for iPhone

In Messenger, sign in and open **Hardened → VGuard → Device and connection checks**. Select **Scan this iPhone**. The entry appears only for accounts with current signed Hardened access. Results stay in memory until you leave the screen, lock Messenger, switch away from the app or lose access.

## Understand the results

- **Review** flags a specific setting worth confirming. A proxy can be required by an employer or school. A flag alone does not establish monitoring.
- **Not checked** marks an unavailable reading or a limit of iOS. Follow the instructions in the row.
- **Checked** means the specific check returned the stated setting.
- **Information** gives context about the connection or Messenger permissions.

The device scan reads local settings. It never requests new permissions, reads photos or messages, records audio, downloads proxy rules, contacts a test server or sends results to Vellivex. Messenger’s regular activity, including account access checks, continues separately.

The network section follows changes to the iOS route, DNS availability and proxy recommendation for Messenger while the page is open. It cannot identify every Wi-Fi change, validate DNS answers or assess the integrity of routers, carriers and other devices. An available route does not establish internet access. The screen protection relies on iOS reporting recording or mirroring. Individual screenshots and external cameras are outside its scope.

iOS prevents this app from examining private data in other apps and system files. VGuard cannot certify that an iPhone is free from spyware. For additional checks, use [Apple Safety Check](https://support.apple.com/en-gb/guide/personal-safety/ips8f999254d/web) and [review configuration profiles](https://support.apple.com/en-gb/guide/personal-safety/ips327569a75/web). Verify who controls a profile before making changes.

## Review several iPhone settings with one unlock

1. Under **Hardened → PIN, keyboard and erasure**, set a Messenger PIN. With signed Hardened access, scan and select **Review iPhone settings**. Messenger locks immediately and deletes the report. Only general setting names, instructions and your temporary tick marks remain visible.
2. Open Messenger permissions or notification settings using the iOS shortcuts. For other pages, follow the steps in the checklist. The iPhone keeps other apps’ permissions and network access outside this scanner. Check **Settings → Privacy & Security** and [per-app mobile data settings](https://support.apple.com/en-gb/109323) yourself. An app with mobile data disabled may still use Wi-Fi.
3. Return after each step and tap **Mark reviewed**. A tick records only your choice. The app does not change your settings. The checklist closes after ten minutes, capture, App Lock reset, interrupted access, revocation observed by Messenger, account changes or iOS closing the app. Locking the iPhone ends it when iOS reports that protected data is unavailable.
4. Choose **Unlock and return to VGuard**. Unlock normally with the PIN or biometrics. Select **Scan this iPhone** for new readings. **Discard checklist** leaves Messenger at its regular unlock screen. Without a Messenger PIN you can still open Messenger settings directly from the scan.

## Maximum Protection

Set a normal Messenger PIN and compare contact codes first. In VGuard choose **Enable Maximum Protection** and enter your normal PIN. Both enabling and returning to standard settings require that PIN. Incorrect attempts share the persistent App Lock limits. The emergency code works only on the lock screen.

The preference stays in this signed-in account’s device-only Keychain entry. VGuard rechecks the signed Hardened grant, account, device, foreground and lock state. A missing grant leaves chats paused. To release the hold after expiry, use **Hardened → Return to standard settings**. This cannot grant access to the scanner.

Maximum Protection allows private notes on this iPhone and text and relay calls in existing, trusted, previously compared direct chats. Open the verified conversation on each phone, then review the call. A relay must be available. Calls need Messenger to remain open and unlocked. Private groups, their pending sends and conference calls remain paused in this mode. Delivery still checks the signed directory, room, device keys and signing log. Attachments, retries, group calls, invitations, contact links, new chats, contact changes, My day, V Cipher, disabling App Lock and Start fresh are held. Attachments already received remain stored until their regular deletion. Opening an attachment and fetching its media are blocked. Existing emergency controls remain available. An armed emergency PIN can coexist with Maximum Protection. Pending account changes must finish first. Enabling this mode clears the clipboard item if Messenger still owns it and turns off optional GitHub list downloads. Encrypted sync and account checks continue.

While open and unlocked, Messenger asks its own server which devices are signed in. It checks on entry and about every four minutes on a stable connection. A failed result, another device, a missing current device or evidence at least five minutes old pauses protected operations. Review the signed-in devices and choose **Check signed-in devices again**. This relies on the server’s reply and does not sign out another device. The checklist and scan never display device addresses or names.

**Private notes** save only on this iPhone in this account’s encrypted data. They do not sync or migrate between phones. Choose an expiry or keep a note until deletion. A timed note hides at expiry using the device clock. Storage cleanup runs when the notes are open or next accessed successfully. Drafts clear on leaving. Signing out removes the account’s local notes.

Maximum Protection requires **Hold to read** even if you usually leave it off. Hold a message to reveal its text, or focus the message and hold Return or Space on a connected keyboard. Release to hide the text. The concealed message exposes only the **Hold to read** prompt to accessibility tools. Names, times and drafts remain visible. Message search is unavailable in this mode. Returning to standard settings restores the previous Hold to read choice on this iPhone.

While Messenger is open and unlocked the mode watches the route and resamples local proxy rules about every ten seconds. An unknown path, unavailable DNS, configured or unknown proxy, or sample older than eighteen seconds pauses chats. A change of network type closes the conversation and clears its draft. This cannot recall requests already sent, identify networks with the same interface type or block other apps. Direct proxy selection cannot prove the absence of interception or establish that a VPN is active.

## What happens during a scan

On a supported iPhone, a temporary Secure Enclave key signs a fresh local challenge. VGuard verifies that signature and discards the key. The check does not ask for authentication. A successful hardware operation cannot establish system integrity, prove the absence of a jailbreak or attest a remote service. The simulator reports this operation as unavailable.

While the scan page remains unlocked and active, VGuard listens for network route changes. It samples Messenger’s camera and microphone permissions, separate Photos read and save permissions, notification previews, key conflict state and local proxy rules about every ten seconds. An in-app banner highlights changes including expanded access and a different proxy destination. Changes can be legitimate. Review the affected setting and confirm an unexpected proxy with the network administrator. Leaving the page, locking or losing the signed grant clears the report. There is no background monitor, cross-session comparison or record of activity in other apps. Short-lived changes between samples can be missed.

## Review a domain without opening it

1. Open **Settings → Privacy & Security → App Privacy Report**. Review the app associated with unexpected sensor or network access. If you just enabled this report, iOS needs time to collect activity.
2. Type a single ASCII hostname into **Local domain check**. Use **Check locally**. URLs, addresses, ports and wildcard patterns are rejected.
3. VGuard lowercases the hostname, removes one final dot and compares its SHA-256 digest to exact entries on the iPhone. A match warrants review. Shared hosting, legitimate use and changes of ownership are possible. Missing entries and unlisted subdomains can escape detection.

Static proxy hostnames reported by iOS for Messenger receive the same local check during a scan. VGuard never fetches proxy scripts or contacts entered hosts. It keeps a temporary comparison token for proxy changes only during this scan. The public list has no access to reports or entered names. iOS cannot use the Android package and certificate entries to inspect other apps.

The signed starter list is bundled with Messenger. **Check for list updates on opening VGuard** is off by default. Enabling it applies to this signed-in session and grant. Opening VGuard again or choosing **Check for updates now** downloads one file from GitHub over HTTPS. GitHub can observe the connection address and time. The request contains no hostname under review, user identifier, receipt or version history. The app accepts no redirects and caches only the validated public file with device protection and backup exclusion. No scheduled background requests are made.

The file must fit within 262,144 bytes. A pinned P-256 key verifies the exact signed bytes. The app rejects malformed rows, duplicate or out-of-order entries, future dates, expired downloads, validity longer than 90 days, lower serials and conflicting content for the current serial. A verified local copy can remain available after its expiry with a historical label. Check the displayed source date as well as the expiry. A valid signature confirms the publisher, and coverage depends on the underlying data.

**Source and licence**

Echap, [Stalkerware Indicators of Compromise](https://github.com/AssoEchap/stalkerware-indicators/blob/426156175adc84af7fbdd41486c046f9ecb40436/ioc.yaml), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The starter file uses the 20 October 2026 snapshot. Vellivex extracted, sorted and deduplicated the package IDs and certificate fingerprints, combined the website and command-and-control domains, and hashed the normalized hostnames. It contains 1,429 domain digests.

For suspected targeted surveillance, use a separate trusted device to seek professional support before erasing evidence. Check [Apple threat notifications](https://support.apple.com/en-gb/102174) by typing account.apple.com yourself. [App Privacy Report](https://support.apple.com/en-gb/102188) can help identify which apps use sensors and contact particular domains.

## Acceptance checks

Use disposable accounts and fictional content. Run the existing iPhone build and test workflow. After preparing the project and building the tests on a Mac, run `bash apps/messenger/ios/Scripts/ci.sh vguard` from the repository root to run the isolated VGuard tests independently of other services. The full run adds the locked review, device freshness and private note cases. The full test phase also runs the VGuard suites alongside the signed pass and interoperability tests. A skipped or missing VGuard case fails its phase. For physical acceptance, record only the device model, OS, build, actions and outcomes.

1. Check signed-out, offline Vault, signed-in free and expired access. Each must have no VGuard entry. Use a current signed Hardened account and open the scan.
2. Scan after declining Messenger camera or microphone access. The row should reflect the decision. Confirm that no permission is requested and no recording starts. Review selected and full photo access separately on a test phone.
3. Open Messenger settings using the button and return to the app. The previous report must be gone. Repeat after locking, switching tabs, screen sharing and cancelling a scan. Start a fresh scan and check that no earlier results reappear.
4. With the report open, change between Wi-Fi and mobile data, then disconnect. Allow time for iOS to update. A missing route must not retain the previous DNS or proxy recommendation. Confirm that the network details never display addresses, network names or proxy credentials.
5. Let a disposable Hardened grant expire or revoke it via an approved test fixture. Once the app observes expiry or revocation the entry and report must disappear. Check a different signed-in account and a new scan.
6. Check VoiceOver, large type, scrolling and landscape layouts. The status labels should remain readable without colour. A report with zero review flags still needs visible limits and manual checks.
7. Check that a new session makes no VGuard request. Opt in and confirm a single fixed GitHub request when reopening. Turn it off and verify that requests stop. End the session and confirm that a new session starts with updates off.
8. Use a reserved example hostname, mixed case, one terminal dot, a URL, an IP address and an invalid label. Verify that the input clears, no lookup leaves the device, and the result disappears on locking or leaving.
9. On a physical test iPhone, check hardware signing without a prompt. Compare the unavailable simulator result. No test outcome should imply a clean device. Recheck with VoiceOver and large text while the change banner is visible.

10. Use disposable trusted and unverified contacts. Enable Maximum Protection with a normal PIN. Reject incorrect PINs and the emergency code in settings. Reopen only the previously compared chat. Confirm text exchange and one-to-one relay calls. Check that attachments, direct network calls without a relay, group calls, links, invitations, retries, account replacement and App Lock removal stay unavailable.
11. Start with **Hold to read** off. Enable Maximum Protection and check the switch is on and locked. Verify that VoiceOver cannot read a concealed message and that message search is unavailable. Test press and release, Return and Space, moving keyboard focus, leaving the app and starting screen recording. Return to standard settings with your PIN and confirm the switch is off. Repeat with the switch initially on and confirm it stays on.
12. Change between Wi-Fi and mobile data. Verify the conversation closes. With a controlled test proxy, check that chats pause and return only after its removal and a fresh reading. Change to an expired test grant. Confirm the scanner is hidden, chat remains paused, and a normal PIN can release the hold. Sign out, then verify a new account has no inherited preference.
13. Use **Review iPhone settings** after a scan with App Lock. Switch between the two supported shortcuts and manual settings several times. Verify that only the public checklist appears until normal unlock. Repeat with a changed account, removed permission, screen sharing, device lock and ten-minute expiry. Check read and save permissions for Photos separately.
14. Use a disposable test account and a controlled second sign-in. Confirm that a fresh check pauses conversations and calls. Remove the extra test device, confirm the next successful check and reopen the verified chat. Test an interrupted check, a network change and the regular PIN exit path.
15. Use a synthetic private note with five-minute expiry in each mode. Confirm timed hiding and deletion on review. Test leaving an unsaved draft, holding to read a saved note, shuffled typing, signing out and signing in with a separate test account.

These checks use signed public indicators and synthetic examples. They do not establish detection rates against live spyware or constitute independent forensic validation.


## Online tool controls and change history

With current Hardened access, block individual embedded tools or a listed destination on this iPhone. A blocked dependency also holds other tools that need it. The check includes sign-in and approval destinations. A signed-list match or unavailable required check can also stop a tool. Review the reason before changing a rule. The rules belong to this account on this phone. They do not filter other apps or general device traffic.

While the report is open, the foreground check runs about every five seconds. Review up to twelve recent changes, with warnings kept first. The history is temporary. Location checks look at permission and precision without requesting coordinates.
