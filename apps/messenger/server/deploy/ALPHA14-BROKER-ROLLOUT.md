# Messenger Alpha14 broker update

This procedure installs the account-bound erasure broker on the existing Vellivex Messenger service. Existing app users keep their identities, credentials, rooms and sessions. The backup and service restart briefly interrupt messaging. Use the current owner-approved host session and an independently confirmed, tested release commit.

## Build the operator archive

In the matching source checkout, replace `RELEASE_COMMIT` below with the approved full Git commit. The builder reads four production Python files and the operator instructions from that revision. Each module has a before-and-after SHA-256 entry. The same revision produces the same archive bytes.

```sh
release_commit=RELEASE_COMMIT
python3 apps/messenger/server/deploy/build_broker_bundle.py "$release_commit" alpha14-broker.tar.gz
```

Transfer the archive into the Messenger service owner's private directory using the existing operator route, or build it there from the same verified commit in a separate checkout. Use the release owner's independently recorded archive SHA-256. Keep the original installed checkout at its current location.

```sh
printf '%s  %s\n' 'APPROVED_ARCHIVE_SHA256' alpha14-broker.tar.gz | sha256sum -c -
umask 077
mkdir alpha14-delivery
tar -xzf alpha14-broker.tar.gz -C alpha14-delivery
cd alpha14-delivery/alpha14-broker
sha256sum -c SHA256SUMS
python3 release_broker.py preflight
```

The helper checks the installed source under `/opt/vellivex/v-security-suite`, the ownership of the existing state directory, the pinned Synapse 1.165.0 runtime, Docker Compose configuration and the four paths already allowed through Caddy. It also checks that Matrix answers and that the proposed status path is unavailable before the release. A source mismatch requires comparison with the actual installed version. Preserve unrelated local changes.

## Back up the running service

Before the update, run the installed `vellivex-messenger-backup.service` from an operator session with systemd privileges. The existing service creates an encrypted archive and validates its stored size and SHA-256 against S3. The archive is written under `/srv/vellivex-messenger-backups` and accompanied by a checksum receipt. Use the named archive from that run. Keep recovery keys, passwords and account data off the terminal transcript.

```sh
sudo systemctl start vellivex-messenger-backup.service
sudo systemctl show vellivex-messenger-backup.service --property=Result --property=ExecMainStatus
sudo journalctl -u vellivex-messenger-backup.service -n 12 --no-pager
```

Continue after the service reports success and its log confirms the fresh S3 verification. Return to the extracted archive directory in the service owner's session. Substitute the verified archive basename produced by that run.

```sh
python3 release_broker.py install --verified-archive /srv/vellivex-messenger-backups/VERIFIED_ARCHIVE.age
python3 release_broker.py status
```

Installation takes the same deployment lock used by the maintained administration tool. It checks the local backup digest against the off-host receipt, saves rollback copies of the affected source and Caddy configuration, stops Synapse, installs the reviewed files and starts Synapse. The broker migrates its existing SQLite state in place. The proxy exposes only the four named erasure routes and retains the existing email and Matrix routes. New enrollment requires a signed-in device and independent proof of access to its account email.

The production acceptance check reads the public Matrix versions and requests the account-status endpoint with an empty JSON object and no access token. The expected denial is HTTP 401 with `M_MISSING_TOKEN`. No test account is enrolled or deleted. The isolated server smoke test covers actual enrollment, revocation and account deactivation.

After acceptance, run the maintained backup service again and check its S3 receipt before promoting the client. Alpha14 backs up sanitized pending and completed closure records. A recovery from an old snapshot must reconcile closures that occurred after the snapshot before reopening traffic. Users re-enroll any still-desired unused emergency credential after a restore.

## Rollback and interruptions

```sh
python3 release_broker.py status
python3 release_broker.py rollback
```

If installation fails before opening the new routes, rollback restores the reviewed original module bytes and starts Synapse using the existing database. Additive SQLite columns are preserved. After the routes may have opened, rollback closes the new routes and keeps the updated server code and closure ledger to honor decisions users have already made. Pending requests already accepted by the server can finish. Standard Messenger remains available through the earlier ingress. Diagnose any broker failure before reopening enrollment.

The private directory `/srv/vellivex-messenger/alpha14-broker-rollback` records the release phase and prior source. Preserve it across retries and inspect the status after a disconnected terminal or host interruption. Read the existing deployment README for replacement-host restores. A release rollback does not overwrite the current account database with a historical snapshot.
