# Stockholm billing and group invitation update

This package upgrades the existing Alpha21 server. The group invitation status check uses its existing authenticated lease endpoint. The only additional public path accepts signed Stripe events. Enabling new paid checkouts is a separate merchant operation. The source install keeps the existing complimentary cohort and issuer.

Build the archive in the approved checkout and compare its SHA-256 with the operator's independently recorded digest. Run these commands as the existing service owner inside the extracted `alpha21-billing` directory. Use the host's currently installed group option for every check. Stockholm already uses `--group-calls`.

```sh
sha256sum -c SHA256SUMS
python3 release_alpha21.py preflight --group-calls
sudo systemctl start vellivex-messenger-backup.service
sudo systemctl show vellivex-messenger-backup.service --property=Result --property=ExecMainStatus
python3 release_alpha21.py install --group-calls --verified-archive "$VERIFIED_ARCHIVE"
python3 release_alpha21.py status --group-calls
```

Set `VERIFIED_ARCHIVE` to the completed encrypted off-host backup's local file, which has a matching verification receipt. Expect a brief restart and reconnection for ongoing calls. Compare the aggregate complimentary count before and after. The operator checks the exact preceding source, public issuer and ingress. Before merchant activation the event route returns 503. An enabled endpoint rejects an unsigned event with 400. All group endpoints and the web tools endpoint still require a Messenger access token.

To undo this software upgrade before changing billing settings, run the following commands in the same extracted directory. The private rollback snapshot contains the previous source and settings. A subsequent merchant configuration change causes rollback to stop before a restart. For an installation already accepting payments, keep the live reconciliation and cancellation path available and review the deployment history before changing versions.

```sh
python3 release_alpha21.py rollback --group-calls
python3 release_alpha21.py status --group-calls
```

For optional commercial activation follow HARDENED-BILLING.md. Use the existing receipt issuer and verified backup. Install the restricted API key and the dedicated destination's signing secret through the deployment owner's protected session or secret manager. The configuration command takes private file paths. It sends read-only checks to the identified Stripe account and verifies the price, portal, and endpoint. A fresh production customer can buy only by choosing the upgrade in their signed-in app and confirming the monthly price in Stripe Checkout. All payment and cancellation acceptance tests can run in the separate Stripe sandbox.
