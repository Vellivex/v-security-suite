# VGuard in Messenger Alpha 56

Install the signed Android test update over Alpha 55. Back up test chats first. Stop if Android asks to erase data or uninstall the app. Keep one phone signed in per account. For this alpha, use fictional accounts and data.

## Check this phone

Under Hardened tools, open **VGuard** and tap **Scan this phone**. A current paid or complimentary Hardened receipt for the signed-in account is required. The scan runs on demand without starting a VPN. Review the warnings and any areas marked **Not checked**. Return to Android settings to review a permission. Reopen VGuard and scan again after changing it.

- Review an unfamiliar service that can see the screen, use gestures, read notifications or administer the phone. Many legitimate assistive tools need these privileges.
- Inspect sensitive permission combinations. A grant means an app may have access. Android and GrapheneOS can limit actual access further. App IDs may be difficult to recognise. Verify the publisher and installation source independently.
- The reference list can match a package ID or a signing certificate record. A match needs investigation. A shared certificate, reused ID or legitimate monitoring app can trigger a warning. If changing a setting could alert someone, consider seeking help from a different trusted device first.
- For the current route, check Wi-Fi protection where available, login portals, proxies, VPN and Private DNS. Scan again without leaving this screen to compare route settings. The phone cannot certify the router, mobile network or DNS provider. Private DNS comparisons cover the mode only.
- Review system updates even if the security patch is recent. A date older than 90 days prompts review. A recent date does not establish that all fixes are installed.
- On a supported Pixel with GrapheneOS, use [Auditor](https://attestation.app/about) separately on a trusted second device to check verified boot. Messenger does not attest the operating system.

No app names, findings or network settings are sent to Vellivex by the scan. The Hardened menu can refresh account access online. The scan does not read messages, inspect files, test nearby devices, scan other Android profiles or run in the background. Leaving the scan, locking the app, changing accounts or losing verified access clears the visible results. An attacker controlling Android could hide activity or falsify results.

## Optional app firewall

From VGuard, open **App firewall**. Only selected apps are blocked. Review apps sharing an Android identity. Starting it can replace a VPN and interrupt internet access for selected apps. It does not conceal your public IP. Stopping the firewall reopens access. The existing standalone experimental firewall does not contain the Messenger scan.

## Testing the update

Use a test account without Hardened and confirm the VGuard entry is absent. With a current test grant, try scanning with Wi-Fi off, on a trusted Wi-Fi network, with a VPN and after switching to mobile data. Confirm no permission or VPN consent prompt on scan. Recheck after locking the screen, switching profiles, restarting and signing out. On a separate synthetic profile, exercise the expiry of a short test grant. Do not install monitoring software for testing. Use synthetic identifier fixtures in the automated suite.

Record the app and OS versions, pass or failure and whether checks were available. Do not submit device inventories, account names, screenshots of real findings or network information. This test release has no independent security audit. Physical-device behaviour, missed detections and false positive rates require separate evaluation.

## Reference data

Echap, [Stalkerware Indicators of Compromise](https://github.com/AssoEchap/stalkerware-indicators/blob/426156175adc84af7fbdd41486c046f9ecb40436/ioc.yaml), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Snapshot of 20 October 2026. Derived by extracting, sorting and deduplicating stalkerware package IDs and certificate fingerprints. The app includes 615 unique IDs and 473 certificate identifiers. These are incomplete historical indicators. Updates ship with reviewed Messenger releases.
