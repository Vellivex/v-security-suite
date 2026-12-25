# VGuard Maximum Protection in Messenger Alpha 59

Use this Android test build with fictional conversations. Back up first. Choose **Update** over Alpha 58. If Android asks you to uninstall or erase data, stop. Use Android 8 or newer on ARM64 or x86-64. GrapheneOS uses the same APK. Test the settings on your particular device.

## Review several Android settings with one Messenger unlock

1. Open **Your profile → Hardened tools → Device protection → VGuard**, then tap **Scan this phone**. This needs current Hardened access.
2. Tap **Review in Android**. Check the setting yourself, then press Android’s **Back** button. VGuard shows a checklist of system shortcuts. Choose the next category or reopen a page. Several suggestions may lead to the same page.
3. Choose **Unlock & return to VGuard** when finished. If App Lock is enabled, unlock once with your normal PIN or fingerprint. Tap **Scan this phone** for fresh results.

Messenger still locks. The checklist displays general setting names and progress only. It never changes Android settings or confirms that a problem was fixed. The detailed scan clears when you leave and monitoring stops. The checklist expires after ten minutes. Locking the phone, leaving the checklist, changing account, losing access or Android closing the activity can end the review early.

## Set up Maximum Protection

1. Use one signed-in phone for the account and review your linked devices. Confirm contact verification numbers in person or over a separate trusted channel. An unexpected change needs a fresh check.
2. Set a regular Messenger PIN in **Your profile → App Lock**. Keep it safe.
3. With current Hardened access, open **Your profile → Hardened tools → Device protection → VGuard → Set up Maximum Protection**. End any call first. Read the restrictions and confirm with the regular PIN.
4. Check the status above the inbox. Choose **Review** to retry a paused check or turn the mode off with the regular PIN. Review held messages and scheduled backups before turning it off. Sign-out clears this choice.

## What changes

- Messenger checks its existing server for linked devices while unlocked, usually every four minutes. A second device, a failed or stale check, missing access, a missing lock or an unexpected firewall stop can pause new messages and calls. A successful check is usable for less than five minutes. This relies on the server's device list and does not detect every takeover, sign out other devices or end all existing calls.
- Use verified one-to-one text, private notes and relay-only direct calling. Group sending and calls, file transfers, rich previews, forwarding, location sharing and history transfers are restricted. Scheduled backups pause. The call relay has limited availability. A reported headset removal ends the direct call, though audio can switch before Android reports it.
- Messenger locks on leaving, hides alert previews, disables quick replies and uses hold to read. Regular account deletion and Start fresh require exiting this mode. Access expiry pauses protected sending. The PIN still lets you restore normal settings.
- This is a choice for this sign-in. Existing history stays on the phone. Previously saved or shared copies are outside these controls.

## Review outgoing connections separately

Open **App firewall** to review apps that can access the internet. Check the list and confirm which ones to block. The selection is specific to this Android profile. A shared Android identity can affect several packages. Leave essential services alone. Android can require replacing another VPN. The firewall uses a local VPN interface to drop selected traffic. It does not provide a remote VPN or read encrypted messages.

Unselected and newly installed apps can connect. Reboot, VPN loss or access expiry can stop blocking. Review an interruption immediately. Apps may send queued data when blocking ends. The review and traffic counters cannot identify a recipient or diagnose spyware. On GrapheneOS, also review individual apps' **Network** permission in system settings.

See [VGuard scans, optional list updates and foreground checks](alpha57-android.md). No scan, verified contact or server response proves that a phone, Wi-Fi connection or account is uncompromised. Check results on physical devices before relying on them. Automated checks are not an independent security audit.
