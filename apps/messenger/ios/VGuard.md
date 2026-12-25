# VGuard for iPhone

In Messenger, sign in and open **Hardened → VGuard → Device and connection checks**. Select **Scan this iPhone**. The entry appears only for accounts with current signed Hardened access. Results stay in memory until you leave the screen, lock Messenger, switch away from the app or lose access.

## Understand the results

- **Review** flags a specific setting worth confirming. A proxy can be required by an employer or school. A flag alone does not establish monitoring.
- **Not checked** marks an unavailable reading or a limit of iOS. Follow the instructions in the row.
- **Checked** means the specific check returned the stated setting.
- **Information** gives context about the connection or Messenger permissions.

VGuard reads local settings. It never requests new permissions, reads photos or messages, records audio, downloads proxy rules, contacts a test server or sends results to Vellivex. Messenger’s regular activity, including account access checks, continues separately.

The network section follows changes to the iOS route, DNS availability and proxy recommendation for Messenger while the page is open. It cannot identify every Wi-Fi change, validate DNS answers or assess the integrity of routers, carriers and other devices. An available route does not establish internet access. The screen protection relies on iOS reporting recording or mirroring. Individual screenshots and external cameras are outside its scope.

iOS prevents this app from examining private data in other apps and system files. VGuard cannot certify that an iPhone is free from spyware. For additional checks, use [Apple Safety Check](https://support.apple.com/en-gb/guide/personal-safety/ips8f999254d/web) and [review configuration profiles](https://support.apple.com/en-gb/guide/personal-safety/ips327569a75/web). Verify who controls a profile before making changes.

## Acceptance checks

Use disposable accounts and fictional content. Run the existing iPhone build and test workflow. After preparing the project and building the tests on a Mac, run `bash apps/messenger/ios/Scripts/ci.sh vguard` from the repository root to run all eight VGuard tests independently of other services. The full test phase also runs the VGuard suites alongside the signed pass and interoperability tests. A skipped or missing VGuard case fails its phase. For physical acceptance, record only the device model, OS, build, actions and outcomes.

1. Check signed-out, offline Vault, signed-in free and expired access. Each must have no VGuard entry. Use a current signed Hardened account and open the scan.
2. Scan after declining Messenger camera or microphone access. The row should reflect the decision. Confirm that no permission is requested and no recording starts. Review selected and full photo access separately on a test phone.
3. Open Messenger settings using the button and return to the app. The previous report must be gone. Repeat after locking, switching tabs, screen sharing and cancelling a scan. Start a fresh scan and check that no earlier results reappear.
4. With the report open, change between Wi-Fi and mobile data, then disconnect. Allow time for iOS to update. A missing route must not retain the previous DNS or proxy recommendation. Confirm that the network details never display addresses, network names or proxy credentials.
5. Let a disposable Hardened grant expire or revoke it via an approved test fixture. Once the app observes expiry or revocation the entry and report must disappear. Check a different signed-in account and a new scan.
6. Check VoiceOver, large type, scrolling and landscape layouts. The status labels should remain readable without colour. A report with zero review flags still needs visible limits and manual checks.
