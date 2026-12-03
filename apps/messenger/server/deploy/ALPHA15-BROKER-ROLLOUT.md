# Messenger Alpha15 pilot deployment

The Android update uses the existing Matrix homeserver for encrypted chat and media. The server update applies an upload budget and enables four in-memory call-signalling routes. The three Hardened routes require a signed-in local account. A server without billing configuration returns an unavailable status. The package carries no billing credentials, issuer private key, TURN service or paid infrastructure.

Build the verified bundle from the release source.

    python3 apps/messenger/server/deploy/build_broker_bundle.py RELEASE_SHA /tmp/alpha15-broker.tar.gz

Transfer the bundle to the owner of the existing Messenger service. Check its SHA-256 against the build output, extract it in a private directory and run the read-only preflight.

    cd alpha15-broker
    sha256sum -c SHA256SUMS
    python3 release_broker.py preflight

Check the existing hosting, transfer and backup allowances and free disk before allowing pilot uploads. The meter reserves bytes for each accepted attempt. Closing the seven new ingress routes does not stop Matrix uploads. In an allowance incident, disable uploads through the existing media budget or close the media upload path at the proxy. Use the operator's existing hosting limits for download and backup traffic; the application upload meter measures incoming bytes only.

After authorisation for the live change, start the installed encrypted backup service, check its journal and verified off-host receipt, then apply the reviewed bundle. The service stops briefly to back up and install the update. The install validates the existing source and proxy, checks the encrypted archive and preserves rollback copies. The deployment script requires the basename from the completed backup.

    sudo systemctl start vellivex-messenger-backup.service
    sudo systemctl show vellivex-messenger-backup.service --property=Result --property=ExecMainStatus
    python3 release_broker.py install --verified-archive /srv/vellivex-messenger-backups/VERIFIED_ARCHIVE.age
    python3 release_broker.py status

The public check verifies Matrix availability and authenticated-only access to account closure, Hardened and call polling. Use dedicated test accounts for the two-device pilot. The billing operator procedure covers the issuer, subscription price and checkout. Keep production checkout disabled until the signed Android app has the matching issuer, testing has passed, and the checkout shows the correct Vellivex identity.

The existing backup job should be run and verified again after installation. New snapshots include consistent copies of the media budget and billing references when present. Restoring holds new checkout creation for billing reconciliation. Existing signing and Stripe credentials have their own owner-controlled recovery procedure. Room and device call state expires in memory.

If a check fails, run the following from the same extracted release directory.

    python3 release_broker.py status
    python3 release_broker.py rollback

Rollback restores ingress. It retains billing references, budget usage and user decisions after exposure. Evaluate existing subscribers before closing billing access.
