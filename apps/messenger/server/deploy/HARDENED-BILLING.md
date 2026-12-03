# Messenger Hardened billing

Everyday Messenger is free. Hardened costs £4.99 per month. The service uses hosted Stripe Checkout and its customer portal. Android checks a signed account-specific receipt for offline access through the paid period, for at most 32 days. Existing received V Cipher packages can still be displayed for decryption on the separate Vault after expiry.

## Prepare an issuer

Run the command from the matching Messenger release as the deployment owner. Examples assume the current directory contains `deploy/`, `vellivex_hardened.py` and the installed server requirements. Use the deployment's already-initialized private state. Set `STAGE` to a private directory you own and `AGE_RECIPIENT` to the public X25519 age recipient for separate owner-controlled recovery hardware.

    python deploy/hardened_billing.py --state-dir "$STATE" issuer --public-output "$STAGE/issuer.spki.b64"
    python deploy/hardened_billing.py --state-dir "$STATE" backup-issuer --recipient "$AGE_RECIPIENT" --output "$STAGE/issuer-recovery.age"

The first command creates the P-256 private signing key on the issuer host with owner-only permissions. Repeating it exports the same key's public pin. Both commands leave billing disabled. Securely copy the encrypted backup and staged public pin to independent owner-controlled storage. On the owner’s recovery machine, verify the backup against the public key before shipping the Android pin. This command needs Python with cryptography, the operator source and age. It reads the private key into process memory and prints only the verification outcome.

    python deploy/hardened_billing.py verify-backup --backup issuer-recovery.age --identity "$OWNER_AGE_IDENTITY" --public-key issuer.spki.b64

Keep the recovery identity protected separately from the encrypted backup. Record the verified backup's SHA-256, public pin fingerprint, location and date in the owner's private deployment inventory. Copy only the verified public pin into `apps/messenger/android/app/src/main/assets/messenger-hardened-issuer.spki.b64` before signing the official Android build. The signing key, age identity and Stripe credentials belong outside source control and release artifacts. Keep separate issuers, provider accounts or sandbox environments, Android test pins and deployment states for testing and production.

## Configure and test a subscription

1. Use an isolated Vellivex Stripe sandbox and a dedicated active product with a fixed GBP 4.99 monthly per-unit price. The customer portal must have its own active, non-default configuration. Enable invoice history, payment method updates and cancellation at the end of the current paid period. Disable subscription updates so customers cannot change plans or quantities.
2. Create a snapshot webhook endpoint for the eight events below. For a production deployment use `https://messenger.vellivex.com/_synapse/client/vellivex/hardened/stripe-events`. For a sandbox use the isolated server's HTTPS hostname with the same path. Save the signing secret associated with that endpoint on the private operator host. Use an owner-only file separate from the service key.

       checkout.session.completed
       checkout.session.expired
       checkout.session.async_payment_succeeded
       checkout.session.async_payment_failed
       invoice.paid
       invoice.payment_failed
       customer.subscription.updated
       customer.subscription.deleted

3. The service needs a restricted key for reading prices, Checkout Sessions and their line items, subscriptions and invoices. It must be able to create or expire Checkout Sessions, create Billing Portal Sessions, and cancel subscriptions on account closure. The operator checks the authenticated account and dedicated price with that same key. Use a separate read-only restricted review key for the account, product, price, portal configuration and webhook endpoint lookups. Omitting `--review-key-file` uses the service key for those reads. Configure uses GET requests only. Transfer both the service key and the webhook signing secret through private owner-controlled files. Only the service key and endpoint secret are installed in the private Synapse data directory. The review key stays on the operator host.

   Supply the verified issuer public pin from the signed Android release. The command checks the merchant, product, exact price, portal features, callback URL, event selection and mode before storing billing settings. Repeating it with the same inputs is safe. A matching older configuration receives the portal ID and signing-secret file setting. It preserves the issuer, receipt database, complimentary cohort and unrelated server settings. The secret itself cannot be retrieved by reading the endpoint. Use a signed sandbox delivery to confirm the secret and actual network ingress. Keep the test provider login and both secret values out of the command line and application source.

       python deploy/hardened_billing.py --state-dir "$TEST_STATE" configure \
         --mode test --account-id "$TEST_ACCOUNT" --product-id "$TEST_PRODUCT" --price-id "$TEST_PRICE" \
         --portal-configuration-id "$TEST_PORTAL" --webhook-endpoint-id "$TEST_ENDPOINT" \
         --restricted-key-file "$TEST_KEY_FILE" --review-key-file "$TEST_REVIEW_KEY_FILE" \
         --webhook-secret-file "$TEST_ENDPOINT_SECRET_FILE" --public-key "$TEST_RELEASE_PIN"
       python deploy/manage.py --state-dir "$TEST_STATE" stop
       python deploy/manage.py --state-dir "$TEST_STATE" start

4. With a sandbox account and Android test build pinned to its issuer, check basic Messenger, start monthly checkout explicitly, confirm the amount on Stripe, use Stripe sandbox payment details, then check access in Messenger. Exercise decline, cancel and portal flows, disconnect the phone, open Hardened, then sign out. Verify the second account cannot use the first account's receipt. Account closure must cancel any outstanding subscription. Review provider records and the service response before moving to a separate production installation.

Production activation requires the correct account, invoice and subscription settings, a verified off-host issuer backup, a released Android build with the matching pin, a restricted production key and an explicitly approved activation window. The configure command defaults to test mode. Production uses `--mode live` with the pinned Vellivex merchant, Hardened product and £4.99 price on the Stockholm Messenger host. The operator keeps the private service and webhook credentials outside the normal deployment backup and supplies them when restoring. Keep paid checkout unavailable until sandbox checks and the production merchant review are complete.

Stripe documents [Checkout subscriptions](https://docs.stripe.com/payments/checkout/build-subscriptions), [restricted keys](https://docs.stripe.com/keys), [portal settings](https://docs.stripe.com/customer-management/configure-portal), and [sandbox payment details](https://docs.stripe.com/testing).

## Recover after a snapshot restore

Restore the deployment with the standard backup procedure, including the original identity secret and the latest independently retained erasure ledger. Keep public routes closed. Bring up the restored PostgreSQL database for read-only account matching, and keep Synapse stopped during application of the repair. The deployment restore starts the database. If the issuer was lost, restore it with the release pin the installed app already trusts.

    python deploy/hardened_billing.py --state-dir "$STATE" restore-issuer --backup issuer-recovery.age --identity "$RECOVERY_AGE_IDENTITY" --public-key "$RELEASE_PIN"

Use the owner's protected recovery environment for decryption. Limit recovery identity access to this operation. Configuration and issuer recovery are separate from restoring the normal encrypted deployment snapshot. Supply the correct credential separately.

Every restore creates the private `hardened-restore-review` file. For installations that offered Hardened, recover the known dedicated price and restricted key from the owner's deployment inventory. Substitute `test` for a sandbox restoration. The first pass is a dry run.

    python deploy/hardened_billing.py --state-dir "$STATE" reconcile --mode live --price-id "$PRICE" --restricted-key-file "$REVIEW_KEY_FILE"
    python deploy/hardened_billing.py --state-dir "$STATE" reconcile --mode live --price-id "$PRICE" --restricted-key-file "$REVIEW_KEY_FILE" --apply

The review pages through all open subscription checkouts and all subscriptions at that price. It verifies the amount, quantity, owner binding, session and customer references, local rows, and restored account or pending closure before applying references in one SQLite transaction. The provider receives read requests only. It leaves the hold in place for incomplete pagination, conflicting subscriptions, wrong modes, closed or missing accounts and provider errors. Resolve each case using the owner's billing records before trying again. A recently created customer whose account is missing from an old snapshot requires investigation. Verify recovered service access and pending cancellations before reopening public routes.

If records show the installation has **always been free**, review the complete change and merchant history through the incident date, including any time after the snapshot. Record who checked, which deployment they checked, the evidenced period and the date in a dated private report. The following command requires an explicit owner confirmation and rejects local billing settings, credentials or purchase rows. It works without a Stripe account, and records the report digest on the host.

    python deploy/hardened_billing.py --state-dir "$STATE" reconcile-never-enabled --deployment-evidence "$REVIEW_REPORT" --confirm-never-enabled
    python deploy/hardened_billing.py --state-dir "$STATE" reconcile-never-enabled --deployment-evidence "$REVIEW_REPORT" --confirm-never-enabled --apply

When a live Stripe account exists and is the sole account ever used for this deployment, `reconcile-empty --mode live --restricted-key-file "$REVIEW_KEY_FILE" --confirm-only-billing-account` additionally queries it for historical Messenger-marked subscriptions and open checkouts. Repeat with `--apply` after review. Use ordinary price-based reconciliation if there is any billing history. With uncertain history, keep the hold in place and recover the owner’s deployment records.
