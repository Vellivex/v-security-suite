# Enable contact usernames and links on the existing pilot

This procedure is for the reviewed, single-process tunnel deployment on `messenger.vellivex.com`. Run it as the existing unprivileged service owner from a separate, independently verified release tree. The operator uses the local Docker socket. It makes no AWS calls and needs no storage credentials, decryption key, Matrix access token or SMTP password.

The helper verifies the existing project, pinned images, Compose files, mounted directories, owner, private configuration, broker database, enabled modules and original Caddyfile. It refuses unknown source edits or routes. Keep customised deployments unchanged until their differences have been reviewed. Never copy the staged checkout over live source to satisfy a check.

## Inspect without restarting

Use the absolute path to the staged release’s `apps/messenger/server/deploy/release_contacts.py`.

```sh
python3 -I -B "$contact_operator" dry-run
```

A result of `original` means the reviewed pilot is running. `enabled` means the updated service is running with its matching rollback snapshot. `interrupted` indicates an incomplete change. Inspect the service privately and use the recovery command below. The dry run reads the broker schema and integrity status, checks a migration in memory, inspects local container metadata, verifies mounted bytes, tests unauthenticated loopback routes and asks Caddy to parse its prospective configuration. It never stops or starts services.

## Check the encrypted backup independently

Before a change, verify a fresh age archive in the independent recovery environment. Compare the SHA-256 of the entire encrypted file with the full-object SHA-256 supplied by S3. Check S3 server-side encryption, decrypt with age, test the PostgreSQL custom dump through PostgreSQL 17 `pg_restore` with output discarded, and check the included SQLite snapshots. Keep the decryption identity outside the host.

Use a private file owned by the operator with mode 0600 for the verifier's JSON receipt. Supply the independently calculated encrypted-file SHA-256 separately in lowercase hex. The receipt must contain exactly these fields.

| Field | Required value |
| --- | --- |
| `domain` | `messenger.vellivex.com` |
| `created_at`, `verified_at` | Archive creation and independent verification times as integer Unix seconds within the last 24 hours |
| `encrypted_bytes` | Actual encrypted object size in bytes |
| `s3_sha256` | Standard base64 encoding of the full 32-byte S3 checksum |
| `s3_encryption` | `AES256` |
| `age_decrypted`, `pg_restore_17`, `sqlite_integrity` | Boolean true for each successful check |

The helper checks the receipt fields, freshness and agreement of both digests. The receipt is an operator attestation. Obtain it through the trusted verification channel. The helper cannot authenticate its author or independently test the remote object. A dry run can also check the receipt.

```sh
python3 -I -B "$contact_operator" dry-run --receipt "$receipt" --verified-sha256 "$verified_sha256"
```

## Install during an approved interruption

Allow active calls to finish. Avoid concurrent deployments. The explicit `--restart` flag permits stopping Synapse, activation, proxy recreation and recovery if activation fails.

```sh
python3 -I -B "$contact_operator" install --restart --receipt "$receipt" --verified-sha256 "$verified_sha256"
```

Synapse reads a read-only bind mount at `/module`, so the operator installs the contact modules and updates the pinned email modules on the host. It updates only the archive writer and packer in the older pilot manager. The original erasure, group, signup, startup and billing code paths stay in place. The existing broker adds contact tables and closure triggers on first start. No image build, registry pull or PostgreSQL restart is needed.

Caddy receives only the four extra paths `contacts/self`, `contacts/username`, `contacts/link` and `contacts/resolve` under `/_synapse/client/vellivex/`. Its single-file bind mount requires proxy recreation to use the replacement file. The helper verifies the refreshed mount and checks that each Synapse endpoint rejects unauthenticated requests. It does not exercise an external CDN or the public network. Verify the public route boundary and both mobile clients separately.

## Roll back or recover

```sh
python3 -I -B "$contact_operator" rollback --restart --receipt "$receipt" --verified-sha256 "$verified_sha256"
```

The private `contact-service-v1` snapshot in the deployment state contains original source files, file modes, the prior Caddyfile and a phase marker. Rollback checks those bytes and restores just the changed source and proxy configuration. It preserves newer account and chat data. Repeating an already completed command verifies the running state without another restart.

Rollback leaves the additive broker tables in place. Existing private links are unavailable while those routes are disabled, and can work again on reactivation if still valid. Keep the most recent contact-aware backup. The old backup writer omits the new username ledger. For disaster recovery, use the complete current release on a fresh unpublished host and supply the latest trusted contact-aware archive to `--closures-from`. The legacy pilot restore command cannot read the new archive. Contact links must be reissued after disaster recovery.
