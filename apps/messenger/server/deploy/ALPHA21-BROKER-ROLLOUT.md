# Messenger Alpha21 on the Stockholm pilot

The existing signed-in accounts keep their complimentary memberships. The service continues to use the existing issuer, access ledger, upload budget, subscription settings and database. This update carries the repaired one-to-one call broker, a 12 MiB attachment limit and the authenticated Hardened tools proof endpoint. An operator can also enable three-member calls. Each of the seven group-call endpoints requires a signed-in Matrix device. Call state is held in memory; an active call ends at restart.

Build from the approved full commit in the source checkout. The builder emits a deterministic SHA-256 and a manifest containing the accepted Stockholm pilot source fingerprints, including both previously shipped direct-call broker versions. Transfer through the existing private operator channel, compare the independently recorded archive digest and extract into a separate private staging directory. On the host run the following commands as the existing Messenger owner.

```sh
python3 apps/messenger/server/deploy/build_broker_bundle.py "$RELEASE_COMMIT" /tmp/alpha21-broker.tar.gz
```

Inside the extracted `alpha21-broker` directory, the preflight checks the deployed code, enrolled cohort count and Android issuer, existing authenticated endpoints, allowed proxy paths, Synapse version and generated configuration. Use the same group-call option for preflight and install. Omit the option on both commands to leave group calls disabled. Resolve a mismatch using the recorded production source and the original signed cohort snapshot. Rebuilding the membership list from current signups would include later registrants.

```sh
sha256sum -c SHA256SUMS
python3 release_alpha21.py preflight --group-calls
```

Start the existing encrypted off-host backup job and check its success and matched receipt. In the terminal substitute the exact archive path produced by this run. Give signed-in users the restart window before installation.

```sh
sudo systemctl start vellivex-messenger-backup.service
sudo systemctl show vellivex-messenger-backup.service --property=Result --property=ExecMainStatus
python3 release_alpha21.py install --group-calls --verified-archive "$VERIFIED_ARCHIVE"
python3 release_alpha21.py status
```

Installation verifies the encrypted archive and receipt, saves a private source and configuration snapshot, restarts Synapse and validates Caddy before admitting the new paths. It checks the earlier call and billing endpoints and probes each new route without credentials. After installation use dedicated pilot accounts to verify complimentary access, 12 MiB upload and download, one-to-one media and a three-member call. Check that a nonmember cannot join a call. The browser tools broker requires its separate trusted issuer and database migration for automatic tools sign-in. Existing email-code sign-in is available while that deployment is pending. The checkout configuration and external relay settings are independent of this operation.

To revert the new ingress, module code and homeserver settings, including after an interrupted installation, run the command from the same private package. The operator checks for independent changes before restoring. The active cohort, current accounts, usage meters, media, payment references, issuer and erasure ledger stay in their existing storage. A retry after rollback retains the previous recovery snapshot.

```sh
python3 release_alpha21.py rollback
python3 release_alpha21.py status
```
