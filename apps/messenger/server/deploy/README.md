# Vellivex Messenger private beta deployment

This bundle runs pinned Synapse 1.165.0 with PostgreSQL 17.12 and Caddy 2.11.9 on an owner-controlled Linux host. All three images pin official registry digests for Linux AMD64 and ARM64. The database and homeserver listen on container networks. Only the web proxy has host-facing ports.

Use an always-on host with free disk space, Docker Engine and Compose v2, Python 3.12, and a dedicated Matrix hostname. Real email codes need an authenticated implicit-TLS SMTP identity for a verified sender. Confirm the sender's account plan, shared usage and overage settings before activating it. The existing website has its own mail budget and the Messenger broker cannot enforce that account-wide limit. No hosting or sending service is provisioned by these files.

The optional [monthly call budgets](CALL-MONTHS.md) cover the existing Stockholm relay and conference namespaces after the trials. They require a separate finite approval and remain disabled by default.

## Metadata defaults

New instances and the isolated test homeserver disable presence tracking, require signed-in requests for profiles, disable federated profile lookups and omit an invitee’s profile details from invitations. Synapse is configured to prune IP history after one day. This policy applies to the user IP history table. Last-seen device records, backups, the network edge and abuse controls have separate lifetimes. Existing servers retain their configuration. The generated proxy passes a common Messenger user agent to Synapse and removes the referrer and client hints. The edge can still see original request headers. The service still processes routing information, source addresses, event timing and abuse limits.

The generated proxy also removes the language preference, common advertising and device identifier headers, and common request and tracing identifiers before forwarding to Synapse or the delivery socket. Synapse keeps its trusted source address for abuse controls. The delivery socket receives no forwarded source address from this proxy. The sidecar drops expired per-account rate-limit digests on its regular housekeeping pass, including during idle periods. This clears in-memory counters and leaves message and account retention unchanged.

These defaults do not modify a running host or historical records. Review existing settings against the generated config in an isolated environment. Preserve extra routes, account controls and caller limits. Test sign-in, invitations and calls with disposable accounts and verify an encrypted backup before any production change.

## Optional delivery socket and public log

The default proxy has no private delivery or key directory routes. For a new, isolated deployment with a separately managed [delivery sidecar](../SEALED-DELIVERY.md), add one of these options to `init`.

- `--delivery-socket sealed` routes the health check and five mailbox operations.
- `--delivery-socket sealed-and-log` also routes the public log read and authenticated publish and revoke operations. The directory supports the configured Messenger name and reserved test domains only.

The generated Compose override mounts only the private `delivery-run` directory into Caddy, read-only. The proxy has no sidecar TCP endpoint. Caddy exposes the selected API paths through its usual HTTPS ingress. The tunnel still checks its trusted edge header. Contact lookups and Matrix authentication continue through Synapse.

Run the sidecar as the deployment owner, with read-only code and a separate private data directory outside the socket mount. Its process must share the Synapse network namespace to reach the homeserver at loopback port 8008. A host process and an ordinary sibling container have different loopbacks. Mount the same `delivery-run` directory read-write for the sidecar alone and pass `--unix-socket /run/vellivex-delivery/sidecar.sock` inside that container. Use the corresponding server name and pass `--directory` only for the log mode. The directory must have mode 0700 and contain only the owner’s mode 0600 socket while running.

This option does not start a sidecar, create signing keys, replace existing state or enrol an external witness. Existing services need their previously verified keys, history and a separately tested sidecar backup. The standard Matrix backup omits the sidecar. Never put a database, key or backup in the socket directory. Coordinate sidecar restarts with Synapse namespace changes.

Validate Caddy and Compose against a staging copy before exposing the proxy. Check a disposable account pair, session revocation, a lost socket, anonymous log reads and the pinned public key. With no listener, the selected API requests fail without falling back to a Matrix room. Leave these options off until the local service and backup procedure have been independently checked.

## Install the private instance

Work from a permanent checkout of the reviewed release. Run the commands as an unprivileged host account with Docker access. Keep state outside the checkout. Put the SMTP password in a separate private file owned by that account, with mode 0600.

    messenger_state=/srv/vellivex-messenger
    messenger_tool=apps/messenger/server/deploy/manage.py
    python3 "$messenger_tool" --state-dir "$messenger_state" init \
      --mode tunnel --domain messenger.vellivex.com \
      --smtp-host smtp.resend.com --smtp-username resend \
      --smtp-sender v@vellivex.com \
      --smtp-password-file /path/to/private/smtp-password
    python3 "$messenger_tool" --state-dir "$messenger_state" check
    python3 "$messenger_tool" --state-dir "$messenger_state" start

The operator must be able to create the state directory or have it prepared with mode 0700 and owned by them. Initialization creates separate identity, OTP, session and database secrets, and invites only v@vellivex.com. Choose a dedicated Matrix name and retain it for the life of the account namespace. State survives container replacement.

Choose the HTTPS ingress that matches your host.

- **Named tunnel**. At Cloudflare, route messenger.vellivex.com to http://127.0.0.1:8080 using the host's cloudflared connector. Set the origin HTTP Host Header to messenger.vellivex.com. The host port stays on loopback. The HTTPS edge supplies CF-Connecting-IP, and Caddy rebuilds the forwarding header from that trusted field. Run the connector on a host you control.
- **Direct HTTPS**. Initialize with --mode direct. Point the hostname to the host in DNS-only mode and allow inbound TCP 80 and 443 to Caddy. It obtains and renews the certificate automatically. Caddy rebuilds the forwarding header from the network peer address.

Start-up waits for PostgreSQL and Synapse. Check https://messenger.vellivex.com/_matrix/client/versions. Requests to /_synapse/admin and the federation endpoints should receive 404. Public registration and password login are disabled.

## Enable email signup

New and existing deployments default to invitation-only email sign-in. To allow any supported address to sign up by verifying its email code, explicitly enable public signup after checking the shared SMTP account's current usage and free-plan limits.

    python3 "$messenger_tool" --state-dir "$messenger_state" signup --mode public \
      --day-limit 80 --month-limit 2400

The public defaults allow five attempts per rolling 24 hours and 2,400 per rolling 31 days. The command accepts limits from 1 to 80 per day and 1 to 2,400 per 31 days. It also accepts `--ip-hour-limit` (default 4, maximum 6) and `--email-hour-limit` (default 2, maximum 3). IPv6 requests share a limit within a /64 network. Attempt budgets count failed deliveries. Public signup uses the same code verification, account identities and Matrix login tokens. Synapse's direct registration and password login stay disabled.

These caps cover Messenger code delivery only. Verify the website and any other senders' caps and existing usage before raising them. Keep the SMTP account on its free plan with paid overages disabled. Upgrading an existing broker seeds the aggregate ledger from any challenges present, so the provider's usage remains authoritative for earlier mail. The encrypted backup excludes the email challenge database, including the aggregate ledger. Check provider usage before restoring send capacity on a replacement host.

The command reloads a running service and restores the prior configuration on reload failure. To close public signup, run `signup --mode invite --day-limit 5` on the same state directory. The invite roster, delivery ledger, users and active sessions are preserved. Removing an invitation blocks subsequent email verification for that address in invite mode. Existing Matrix sessions can be revoked separately.

## Test both phones

Use the same HTTPS homeserver in both Android builds. Register two independently controlled invited addresses for a two-person chat. One owner email alone cannot establish a second conversation participant. Add the exact approved second address through the deployment CLI.

    python3 "$messenger_tool" --state-dir "$messenger_state" invite second-tester@example.test

The example is fictional. Use the tester's real authorised address for physical testing. Adding an invitation reloads Synapse if running. Removing an address from the private roster and restarting blocks new verifications and pending codes for that address. Already-issued Matrix sessions need separate revocation.

Install the same verified APK on both phones, sign in to each account, exchange the displayed Matrix IDs, and complete the matching device verification on both screens. Test a fictional message in each direction, then reopen on the recipient and verify the transcript after backgrounding, an offline interval, and network reconnection. Record the Android versions and where the flow stopped, if applicable.

## Boot and recovery

Generate a systemd unit from the installed checkout and deployment state. Install it on the approved host.

    python3 "$messenger_tool" --state-dir "$messenger_state" systemd-unit > vellivex-messenger.service
    sudo install -m 0644 vellivex-messenger.service /etc/systemd/system/
    sudo systemctl daemon-reload
    sudo systemctl enable --now vellivex-messenger.service

The unit starts after Docker and the network. For named tunnels, start cloudflared via its own service.

The account erasure service exposes four JSON POST routes under `/_synapse/client/vellivex/erasure/`. They are `request`, `confirm`, `status` and `execute`. For an existing deployment, add these exact paths to the existing Caddy `@matrix` matcher when updating the module. Keep the configured hostname and forwarding rules. The pinned Synapse 1.165.0 module invokes the same account lifecycle as Matrix client deactivation and denies administrator, application-service and guest accounts. Verify the module against disposable accounts before any Synapse version upgrade.

Install age on the host to encrypt backups. Keep the age identity separately. A backup pauses Synapse while it captures PostgreSQL and media, then resumes it. It includes Matrix identity and signing state, encrypted room and media data, and the invite list. SMTP credentials, OTP challenges, the OTP secret and clear client encryption keys are outside the archive.

    python3 "$messenger_tool" --state-dir "$messenger_state" backup /path/to/new-backup.age \
      --recipient <age-public-recipient>

To restore, initialize a fresh state directory on an unpublished host with the same Matrix name and its current SMTP credentials. Run restore before start. The command checks the archive, server name, empty target database and fresh OTP state. Running, restarting or paused services block restore. The SQL import is transactional; the staged files and interruption guard are flushed to disk before import, and the installed directories are flushed before the guard is cleared.

    python3 "$messenger_tool" --state-dir "$messenger_state" restore /path/to/backup.age \
      --identity /path/to/private-age-identity --closures-from /path/to/current-backup.age
    python3 "$messenger_tool" --state-dir "$messenger_state" check

If restore is interrupted, `restore-in-progress` blocks startup. The original destination files may be retained in `synapse-before-restore`. Keep both while checking the database, restored server keys and destination credentials; do not remove the guard just to start the service. Resolve the interrupted state on the unpublished host before exposing it.

Supply a trusted backup that covers closures through the recovery date. If the original deployment is available, take a fresh backup there first. Use the same file for both arguments when restoring that current backup. An older data snapshot can be paired with a newer closure backup. The server verifies the deployment identity and checks that every closure already recorded in the data snapshot is present in the supplied ledger. A backup can only account for closures it contains.

On start, a recovery process applies those receipts with the Messenger listener closed. It revokes restored sessions and keys, and verifies account-owned media removal for receipts with that scope in the disposable preview. A failed recovery keeps the listener closed and retains the outstanding work for retry. Earlier encrypted archives retain their contents. Restoring discards armed erasure credentials. Users who want an emergency code for an open account can enrol again.

Use trusted backups made by this deployment. A snapshot may predate Matrix session revocations. Verify session state and restore results before reopening the public endpoint. Server backups cannot replace the separately saved Android recovery key. That key restores the account’s encryption keys; in this alpha, it may not restore any earlier messages. Recovered messages still need to pass the app’s normal sender and verified-device checks. Run backups on the owner's chosen schedule.

Official software and provider requirements. [Synapse](https://element-hq.github.io/synapse/latest/setup/installation.html) · [PostgreSQL](https://www.postgresql.org/docs/release/17.12/) · [Caddy](https://github.com/caddyserver/caddy/releases/tag/v2.11.9) · [Cloudflare named tunnels](https://developers.cloudflare.com/tunnel/get-started/) · [Resend SMTPS](https://resend.com/docs/send-with-smtp)

## Stage the 100-person group capacity update

The single-process homeserver uses a per-room lock for local membership changes. The capacity module counts joined and invited people, so accepting an outstanding invitation works even when all 100 places are occupied. Android still checks the identity of each contact. When creating a group with 11–99 invitations, the server also checks that each contact has already joined a two-person encrypted, invite-only conversation with the creator.

Fresh configurations load `vellivex_group_capacity.MessengerGroupCapacity`. For an existing generated deployment, use `python3 stage_group_capacity.py PRIVATE_HOMESERVER_CONFIG PRIVATE_CANDIDATE` from this directory to prepare a separate owner-readable candidate. It preserves the site's other settings and changes the per-room invitation burst from the Synapse default of 10 to 99. The refill rate and the per-issuer and per-recipient settings are preserved. This staging command reads the existing JSON-format configuration and leaves the running service untouched.

For the combined rollout, include `server/vellivex_group_capacity.py` in the reviewed server bundle and install the prepared configuration together with that file in the existing module directory. Use the normal verified backup and restart procedure, and retain the original configuration for rollback. The change needs no database migration, proxy route, relay, billing, or account change. Keep the existing burst and defer installation if the deployment has a custom limit or uses multiple Synapse processes until that setup has been validated.
