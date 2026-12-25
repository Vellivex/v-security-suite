# VGuard reference data

This directory hosts the public data used by the VGuard scanner in Messenger Hardened. VGuard only reads the signed text file. The data contains no code, detection reports or account details.

## Attribution

Derived from Echap, [Stalkerware Indicators of Compromise](https://github.com/AssoEchap/stalkerware-indicators/blob/426156175adc84af7fbdd41486c046f9ecb40436/ioc.yaml), under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The source snapshot is dated 20 October 2026. On 25 December 2026, Vellivex extracted and sorted unique Android package IDs and certificate fingerprints and hashed lower-case website and service domain names using SHA-256. Exact domain matches can include public sites, reassigned names and shared services. A match does not establish an infection.

## Verification

Each file contains an ASCII header with a Base64 DER signature followed by the exact signed bytes, including the final newline. Verify the signed part with ECDSA P-256 and SHA-256 against the public key pinned in the app. The signed part includes the format, revision, issue date, exclusive expiry, source date, upstream revision and attribution. The rows are sorted and unique within the package, certificate and domain groups. The alpha key is dedicated to data updates.

Manually review the source diff and licence before issuing a new version. Use a higher serial, an accurate source date and an expiry within 90 days. Check the packaged and downloaded versions with both clients. No signing credential belongs in the repository or CI. An expired copy can still help as a historical list. It cannot establish current coverage.
