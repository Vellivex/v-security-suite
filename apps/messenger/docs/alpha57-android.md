# VGuard in Messenger Alpha 57

This public Android test update is for fictional conversations. Back up first. Choose **Update** over Alpha 56 while signed in. Stop if Android asks you to uninstall Messenger or erase its data. Use one phone per account. Android 8 or later on ARM64 or x86-64 is required.

Open **Your profile → Hardened tools → Device protection → VGuard**. The scanner needs current paid or complimentary Hardened access. The older standalone firewall does not contain it.

## What to do first

1. Tap **Scan this phone**. Read **Review** and **Not checked** first. The scan checks visible apps in this Android profile, important permissions, special access, the current connection, recent changes and local signs of crashes in Messenger.
2. Check the publisher of any unfamiliar app and review its permissions in Android settings. Powerful permissions can be legitimate. If changing access could alert someone, consider using a separate trusted device to seek help first.
3. Tap **Watch for changes** after scanning to compare connection settings and sensitive access while the report stays open. Starting the watch is optional. Stop it to scan again. Leaving VGuard, backgrounding Messenger, locking it or losing access clears the report and stops the watch.
4. To review a domain offline, enter the exact ASCII hostname. VGuard neither visits the site nor submits the name to a server. It checks exact matches only. A different subdomain can give a different result. Take the same care with the keyboard as with other private text.
5. To update the public reference list, choose **Check for updates now** or **Enable automatic updates**. The second option checks on opening VGuard at most daily for this sign-in. Disable it in the same place. A scan works without contacting the update host.

## What the findings mean

- VGuard can flag matches to historical package IDs, certificate fingerprints and domain hashes. A reused identifier or a shared service may match. A negative result can miss new, modified or hidden threats.
- A permission means an app may have access. The scan does not record what another app actually does or inspect its private files. Installation and update times, overlapping access and local exit counts are context for review. Legitimate upgrades and software faults can explain them.
- The foreground watch compares readings at intervals. It can miss brief changes. Pause, network switching and restricted OS data can interrupt coverage. Returning to the page starts a fresh session.
- Wi-Fi, proxies, VPN and Private DNS are reviewed where Android exposes them. Exact named proxy and Private DNS hosts can be checked against the offline list. No packet capture, browsing history, router login, nearby-device probing or DNS lookup is used.
- The local key exercise creates a short-lived test key, uses synthetic data and checks removal. Android reports the protection level. A process interruption could leave an expired test key until the next scan. A successful key operation does not verify Android itself.
- On supported Pixels including GrapheneOS, use [Auditor on a separate trusted phone](https://attestation.app/tutorial) to verify the operating system. Treat a verification error as a reason to investigate. Even valid boot verification cannot rule out every kind of spyware.
- The optional **App firewall** blocks selected apps locally. Turning it on can replace an existing VPN. It does not hide the public IP address. Scanning does not start the firewall.

## Data and privacy

The scan does not upload your results or app inventory. An optional update requests one fixed file from GitHub, which can see your IP address, time and the request for the VGuard list. The download contains only reference data. The signed public list can be cached locally. No account identifier, entered hostname or phone finding is included in the request. Messenger sign-in and Hardened access checks run separately.

The initial list is derived from Echap, [Stalkerware Indicators of Compromise](https://github.com/AssoEchap/stalkerware-indicators/blob/426156175adc84af7fbdd41486c046f9ecb40436/ioc.yaml) under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Vellivex sorted and deduplicated 615 Android package IDs and 473 certificate fingerprints and hashed 1,429 unique lower-case hostnames from the 20 October 2026 source. The app validates a dedicated P-256 signature and checks revision and time bounds. New lists require publisher review and offline signing. An expired verified list remains usable only as historical information.

## Physical acceptance checks

Use disposable accounts and fictional traffic. Confirm no scanner for signed-out, free or expired access. Check access loss and app lock while watching and while checking a list. With a valid test grant try Wi-Fi, mobile data, offline and a VPN. Check the key result and compare system integrity separately with Auditor. Confirm no background notifications, no findings after leaving, no account switching leaks and clear text at large display sizes. Record only model, OS, version and pass or failure. Do not send real app lists, identifiers, account information or connection details.

This alpha has no independent security certification. A phone app cannot guarantee that a handset, Wi-Fi access point or network is clean.
