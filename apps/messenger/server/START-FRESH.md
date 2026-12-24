# Starting over with Messenger

## Supported flow

The Android Hardened tools offer **Start fresh**. The current service supports permanent closure followed by separate sign-in with a different, unused email. The phone requires the regular App Lock PIN, an active signed-in account, sync and recovery readiness, and the user's acknowledgement of data loss. The PIN check is local. The server separately checks the device session and the deletion code sent to the current address. Standard account deletion remains available independently of Hardened.

A successful closure ends Hardened access on the old account. It cannot free that address for reuse, transfer a subscription, or guarantee that a different address is available. A new email is submitted only at sign-in. Verification of an address already in use signs in to its existing account. Other people's messages, retained uploads, earlier backups, old log entries and copies on other devices can remain.

The client keeps a random receipt for retries in its existing encrypted deletion journal. The service accepts a closure receipt only after it has accepted the user's deletion authorization. A status retry cannot log in, choose an account, create a replacement or recover message keys. Keep the app installed until the service confirms closure.

## Why keeping the email is unavailable

The email broker maps a normalized address to a single Matrix localpart. The broker rejects a closed identity, including after importing a closure record during disaster recovery. Synapse also rejects deactivated accounts. The billing service verifies an immutable checkout reference and subscription owner. Complimentary access requires a signed record for the original Matrix account and exact registration timestamp. Closing this account cancels its subscription and removes that signed membership. Recreating a profile under the same Matrix ID would also risk exposing prior room membership and keys.

Android offers an explanation when **Keep email and Hardened** is selected. This choice sends no deletion request. The current server advertises no replacement capability. Mixing replacement fields into a closure request fails validation.

## Proposed migration for the same email

This design is pending implementation and review. The service can link the two identities, and the user must be told that before giving consent.

1. Introduce a stable account record and an independently generated Matrix profile ID. Existing accounts keep their original billing owner and registration timestamp. Map each email binding to exactly one current profile. Versions must advance monotonically. Never rotate the deployment's email identity secret to rotate one profile.
2. Separate profile retirement from account deletion. Require an authenticated device, a fresh purpose-specific email challenge for profile replacement, explicit consent and local regular PIN verification. Bind the challenge to the current profile and version. Reject changes of device, reuse of a login, closure or emergency code, duplicate replacements and stale requests. Resolve any pending emergency authorization before offering migration.
3. Verify access and reserve capacity before irreversible work. Preserve the purchase record, original provider binding and signed pilot record. Verify each against the stable owner. A receipt for the new profile would require a separate authenticated link to the current profile and a fresh, appropriately scoped grant. Keep provider operations unchanged and forbid reassignment from user-supplied IDs. Old offline receipts may remain valid until expiry, which must be addressed before promising exclusive access.
4. Commit a durable replacement request before retiring the old profile. A high-entropy status receipt must reveal progress only. It cannot authenticate the user or choose a new ID. Freeze conflicting sign-ins and billing changes during the transition. Handle lost replies and crashes by resuming the same operation. Keep ordinary deletion independent so its retries can never apply to the replacement.
5. Revoke old sessions, invitations, private links, device authorizations and mailbox access. Complete Synapse deactivation, backup cleanup and key revocation. Retain a tombstone for the retired Matrix ID. Create a separate profile with fresh keys. Bind it to the stable account only after checking all preconditions again. An old session or receipt cannot be used to sign in as the replacement. Require fresh email verification and start new contact verification, key history and recovery setup.
6. Extend backup import and startup reconciliation to preserve the newest profile version and every retired profile, payment binding and closure. Reject missing, inconsistent or rolled-back state before reopening sign-in. Exercise interrupted transitions on both sides of retirement, subscription cancellation races, prior signed memberships, linked devices, quota limits and restore from older snapshots. Verify physical-device recovery and deletion separately.
7. Advertise a versioned authenticated capability only when all these paths are supported. Old clients and unsupported servers continue to use explicit permanent closure only. Test with disposable accounts and an isolated payment fixture before any rollout.

## Local regression checks

Run from the server directory with the server test environment.

```sh
PYTHONPATH=.:tests python -B -m unittest test_start_fresh test_erasure_endpoint test_email_state test_hardened test_hardened_pilot
```

The Start fresh suite uses temporary databases, synthetic addresses, an in-process mailer, simulated Synapse lifecycle methods and a read-only billing fixture. It checks original receipt signatures and account binding, rejection of unsupported requests, new-address verification, replay handling and retained closures after recovery. It makes no network requests.
