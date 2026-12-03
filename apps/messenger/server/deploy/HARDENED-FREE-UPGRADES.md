# Existing accounts with complimentary Hardened access

The release owner can grant lifetime Hardened access to one frozen list of existing regular Matrix accounts. Each approved account receives a fresh signed 28-day offline receipt through the existing authenticated status endpoint. A member can refresh again after expiry. The original registration timestamp binds the grant to that account's lifetime. Later registrations follow the ordinary subscription rules.

The entitlement creates no Stripe customer, checkout or subscription. A member who already has a separately verified subscription retains access to its billing portal. The operator should discuss that existing purchase with the account owner before changing it.

## Install and grant

Use the exact reviewed server follow-up in a staging directory outside the live checkout, the public issuer asset from the published Android build and the service owner's existing verified encrypted backup. The additional broker and backup manager files use the established Synapse-only restart. The release command verifies the expected original and replacement bytes, restores the original code on a failed health check and checks the existing ingress configuration.

    cd "$STAGED_SERVER"
    python deploy/release_private_pilot.py preflight
    python deploy/release_private_pilot.py install --public-key "$ANDROID_PIN" --verified-archive "$VERIFIED_BACKUP"

Use the previously frozen, owner-only file, its independently recorded SHA-256 and the approved count. Its JSON has an `accounts` array sorted by `user_id`. Each entry contains exactly a local Matrix `user_id` and its original numeric Synapse `creation_ts`. Protect this private source file and its recovery copy. Do not put it in source, APKs or public logs.

    python deploy/hardened_pilot.py --state-dir "$STATE" check-current --snapshot-json "$FROZEN" --snapshot-sha256 "$FREEZE_SHA" --expected-count "$APPROVED_COUNT" --public-key "$ANDROID_PIN"
    python deploy/hardened_pilot.py --state-dir "$STATE" grant-current --snapshot-json "$FROZEN" --snapshot-sha256 "$FREEZE_SHA" --expected-count "$APPROVED_COUNT" --public-key "$ANDROID_PIN"

The first command checks only the original identities and reports a count. The second initializes the fixed membership ledger atomically under the deployment lock and is safe to repeat with the same frozen file. A changed file or membership list fails the check. An account removed after closure stays removed on repeat. An eligible signed-in user opens Hardened and checks access to obtain their offline receipt. The support team can verify eligibility and receipt delivery using counts and synthetic fixtures without collecting users' access tokens.

The server stores a keyed pseudonym, the approved Matrix registration timestamp and a signed membership proof in the private `synapse/hardened-grandfather.sqlite` database. The header records the snapshot digest, originally approved count and release public key. The service validates the original account registration and membership proof before issuing a receipt. The original issuer private key remains protected on the host. Account closure removes the membership before any external subscription cleanup, including when that cleanup must retry.

## Restore

Create and verify an encrypted deployment backup after initialization. New backups include the membership database. The existing separate issuer backup, stable Matrix identity secret and latest erasure ledger remain required recovery materials. Keep the original frozen approval file and its independently recorded digest in owner-controlled encrypted recovery storage. Verify the restored issuer against the public key trusted by the installed app. A changed key fails closed and requires a coordinated Android issuer migration.

After restoring a current backup, run `check-current` against the original frozen file and verified public pin. Run `grant-current` with the same inputs to prune any membership whose original account has since closed, disappeared or changed identity. The existing commercial billing restore hold continues to protect provider actions.

An older backup may predate the free upgrades. Retain a recovered matching ledger when available. With the original freeze, deployment identity secret, published issuer and restored account database available, the same commands rebuild eligible members without granting newer accounts access. If only part of the original cohort exists in that older backup, add `--recover-available-subset` to both commands after reviewing the resulting count. An omitted, deactivated or recreated account remains excluded. Reconcile the original account data before initializing the ledger if those missing members should retain access. Repeating a completed grant can only retain or remove entries.

To roll back the broker follow-up, use the separately staged operator and preserve both the frozen approval and membership ledger.

    python deploy/release_private_pilot.py rollback

The previous broker can serve everyday Messenger. Already delivered offline passes remain valid until their signed expiry. Verify that the next encrypted backup manifest includes the membership database.
