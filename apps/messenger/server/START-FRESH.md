# Starting over with Messenger

## What users can do

**Use a new email** permanently closes the signed-in account and ends its subscription or complimentary access. It requires the regular App Lock PIN, an acknowledged warning, a synced account with recovery ready, and a deletion code sent to the current address. After closure, verify a different, unused email. An address already in use signs in to that existing account. Standard account deletion remains available independently of Hardened.

**Keep email and Hardened** is disabled on existing deployments. On a provisioned service, selected users can replace their profile after turning off emergency deletion, verifying the current email with a separate replacement code, entering the regular PIN and confirming permanent loss of the old profile. The PIN stays on the phone. The service can link the two profiles. The original billing or complimentary membership remains in place. This operation does not cancel a subscription. Verify the same email again after completion, create fresh recovery keys and verify contacts. Email cooldowns and signup quotas still apply.

Both operations clear Messenger on this phone after the server accepts the request. Other devices, recipients, uploads, historical log entries and backups can retain copies. Previously issued offline receipts may work on an old device until expiry. Keep the app installed until completion. Neither operation promises complete erasure or anonymity.

## Server protocol and recovery

Authenticated erasure status advertises `replace_profile_v1` only for eligible accounts. The separate routes below are relative to `/_synapse/client/vellivex/erasure/replace-v1/`.

| POST route | Required data | Effect |
| --- | --- | --- |
| `request` | Current bearer session and email | Checks entitlement and sends a purpose-bound challenge |
| `confirm` | Same bearer session, challenge ID, code, explicit consent and a random receipt | Rechecks entitlement against the original payer, then journals retirement |
| `status` | Receipt only | Reports pending or complete without authenticating, advancing the operation or revealing either ID |

The broker binds a code to the profile generation, registration time, device and session. It verifies the original signed pilot record or provider ownership before issuing access to the current registration. Membership receipts are newly signed for that profile only. No user-supplied destination, payer or subscription is accepted. The server reserves a separate random Matrix ID without login credentials. Retirement invalidates earlier email challenges and contact links. Synapse deactivation removes active sessions and runs its normal backup and room cleanup. Only a fresh email login can reach the new identity. Ordinary deletion later closes the original purchase.

Interrupted requests resume from the persistent journal. Polling cannot trigger deletion. A lost registration reply with an existing unconfirmed destination requires private operator review. The service refuses to adopt an unproven account. A mismatch between the SQLite history and the independently flushed local marker also blocks startup. Never delete a marker or reconstruct it from an unverified database. Neither a local marker nor an old encrypted archive can detect a coordinated rollback of both without a trusted independent latest checkpoint.

## Optional single-process pilot

There is no automatic production activation. The existing contact installer targets a historical release and must retain its pinned hashes. Use a separately reviewed source tree. Follow the backup verification and maintenance checks in [CONTACTS.md](deploy/CONTACTS.md).

1. Run `python3 -I -B deploy/check_profile_stage.py` from the independently verified staging tree as the unprivileged owner. This read-only inspector reports source and prospective proxy digests. It does not approve changes or restart anything. Review any drift before continuing. Verify the current installed broker, proxy routes and dependencies. Confirm a free allowance for both email codes and backup storage. Confirm idle calls, one Synapse process, the existing tunnel, a tested encrypted backup and no outstanding closure, payment or restore work. Keep public access closed during preparation. No new listener, account or subscription is required.
2. Install the matching email, profile, erasure, Hardened and deployment modules together. With Synapse and the proxy stopped, run `python3 -B deploy/manage.py --state-dir "$state" prepare-profile-identity` once as the service owner. This creates an empty ledger and private marker. Keep the existing deployment identity secret and issuer.
3. Add `"profile_replacement_v1": []` to the SMTP email module configuration. This enables lineage-aware login with no accounts eligible for new replacements. Add only the three exact POST paths above to the existing proxy matcher, preserving all other routes. Validate Caddy and recreate the single-file proxy mount. Verify unauthenticated requests are denied. Keep public ingress closed until private checks pass.
4. Before adding any original `vx_` localpart to the allowlist, exercise backup and recovery on an unpublished host. The manager prints a checkpoint combining the encrypted archive digest and signed profile head. Independently verify and retain the latest checkpoint off-host. A supported restore requires the **same complete archive** as source and `--closures-from`, plus `--profile-checkpoint` from independent custody. Never mix versions. If the authoritative current history is uncertain, keep sign-in closed. Verify the restored provider inventory and signed cohort before lifting the restore hold.
5. Enable only approved disposable identities first. Test on physical phones including linked devices, interrupted retirement, sign-in and new recovery. The pilot admits up to 20 original IDs with 16 rotations per identity and 4,096 ledger entries. An empty allowlist stops new replacements while preserving existing bindings and retries. Once used, never downgrade to a broker that ignores this ledger.
6. Before wider rollout, establish independent checkpoint retention after every accepted transition, confirm live mail capacity, verify sidecar mailbox and call cleanup, and exercise disaster recovery on the deployed stack. These steps remain operator work.

## Local verification

Development mode accepts only `profile_replacement_test_accounts` containing disposable `@example.test` addresses and refuses a configured payment provider. Run the following from the server directory in its test environment.

```sh
PYTHONPATH=.:tests python -B -m unittest test_start_fresh test_start_fresh_profiles test_start_fresh_profiles_loopback test_erasure_endpoint test_email_state test_hardened test_hardened_pilot
```

The isolated loopback test uses real Synapse, a temporary mailbox and a throwaway issuer. Other tests use local billing transcripts. No live email, payment, production account or cloud resource is needed.
