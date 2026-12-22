# Vellivex Messenger development server

This isolated Synapse server is for synthetic beta testing. It creates Matrix accounts after verifying an email code. The Matrix client owns its encryption and device keys. This server is independent of the Vellivex website sign-in.

## Run on loopback

From the repository root, use Python 3.12 and install the pinned Synapse package in a virtual environment.

    python3 -m venv /tmp/vellivex-messenger-venv
    /tmp/vellivex-messenger-venv/bin/python -m pip install -r apps/messenger/server/requirements.txt
    messenger_state=$(mktemp -d)
    printf '%s\n' "$messenger_state"
    /tmp/vellivex-messenger-venv/bin/python apps/messenger/server/dev_server.py \
      --state-dir "$messenger_state" --port 8008 --mailbox-port 8025

On a connected test device or emulator, reverse TCP port 8008 with ADB and enter http://127.0.0.1:8008 in a debug build. Use different synthetic addresses ending in example.test. If running instrumentation, reverse port 8025 as well and provide the generated mailbox key as a test argument. The mailbox listener is optional and loopback only. Read the code directly from the private state directory under mail if the listener is disabled. A new state directory starts a fresh server. To reuse accounts, retain both the state directory and its identity key.

## Native sign-in contract

- POST /_synapse/client/vellivex/email/request with {"email":"alice@example.test"} returns {"challenge_id":"…"}.
- POST /_synapse/client/vellivex/email/verify with {"challenge_id":"…","code":"12345678"} returns a Matrix login token and expires_in_ms (60000). Send the original eight-character string including any leading zeros.
- POST /_matrix/client/v3/login with {"type":"m.login.token","token":"…"} exchanges the single-use token for a standard Matrix device session. Preserve the exact server, user and device identity returned by Synapse.
- Network errors and rejections use ordinary HTTP status codes. Application errors use the Matrix errcode and error fields. The alpha HTTP routes accept JSON only.
- A public deployment at its global mail capacity returns HTTP 429 with `errcode: "M_LIMIT_EXCEEDED"`, `vellivex_capacity_exhausted: true`, `retry_after_ms`, and a seconds-valued Retry-After header. Per-IP and per-address throttling uses a generic 429.

The code expires after ten minutes. Five incorrect attempts exhaust a challenge. Each challenge can succeed once. Separate devices can use separate valid challenges for the same account. Requests are limited per address and email, with a daily send cap. Request and verification routes each have a separate in-process budget before accessing SQLite. Mail dispatch runs at most twice concurrently. The dev mailbox's GET /<challenge_id> route accepts the Bearer value in the private mailbox-key file. It returns only the synthetic code and expiry.

## Contact usernames and private links

Usernames and links are optional and disabled by default. Each request uses JSON POST under `/_synapse/client/vellivex/contacts/` with a Matrix device bearer in the Authorization header. Send the exact fields below in the body. Leave the query string empty. Only regular, active accounts on the same homeserver can use these routes.

| Route | Request body | Successful response |
| --- | --- | --- |
| `self` | `{}` | The owner's `user_id`, lowercase `username` or null, `link_active` boolean and integer `revision` |
| `username` | `{"username":"Blue_Name","revision":0}` | Updated owner state. Send null for the username to remove it |
| `link` | `{"action":"reset","revision":1}` | Updated owner state plus a one-time display of the new token. Use `"revoke"` to disable it |
| `resolve` | `{"username":"blue_name"}` or `{"token":"…"}` | Only `user_id` for the exact match |

Use the last observed revision for edits. A stale request returns HTTP 409 with `M_CONFLICT`. Reload the settings before asking the owner to try again. HTTP 409 with `M_USER_IN_USE` covers reserved or unavailable names. An unknown or unavailable match returns HTTP 404. An older deployment can reject the `self` route. Never fall back to a public directory search.

Usernames have 3 to 32 ASCII letters, digits or underscores and must start with a letter. The `vx_` prefix is reserved. Names are case-insensitive. The broker retains a keyed reservation for old spellings so another account cannot take them over. Each account can claim ten new spellings per rolling day. In a one-minute window the broker permits 30 settings reads, ten lookups, five name edits and five link changes per account. It also limits requests by source address and server-wide. HTTP 429 indicates a limit.

A new token is 32 random bytes encoded as 43 unpadded URL-safe base64 characters. The broker keeps only its digest. A link works repeatedly until reset, revocation, account closure, deactivation or disaster recovery. Keep it out of URLs sent to a web server, logs, analytics and crash reports. Anyone who obtains the token and has an eligible local account can recover the Matrix ID. Changing contact settings cannot withdraw an ID someone already learned. Existing chats still use their original Matrix account IDs. Verify identities in the client before trusting a contact.

For the existing tunnel pilot, follow the [guarded rollout](deploy/CONTACTS.md). For a new deployment, install `vellivex_contact_state.py` and `vellivex_contacts.py` alongside the updated email state and auth modules. Update `deploy/manage.py` for backups and add the four exact paths above to the existing Caddy matcher. Keep forwarding and access-log protections. Restart the single Synapse process. The broker creates its contact tables in the existing private SQLite database. It can read active usernames and their associated account IDs. It offers no listing or partial lookup endpoint.

Encrypted server backups include the names and reservations, excluding all link tokens and digests. Use the latest trusted backup for `--closures-from` to recover contact changes as well as closure receipts. Recovery rejects conflicting reservations and stale changes visible across those snapshots. Changes absent from both backups cannot be detected. After a restore, issue fresh private links. Directly copying an old broker database back into service could reinstate stale access and is outside this recovery flow.

## Verification

    PYTHONPATH=apps/messenger/server /tmp/vellivex-messenger-venv/bin/python -m unittest discover -s apps/messenger/server/tests
    /tmp/vellivex-messenger-venv/bin/python apps/messenger/server/tests/smoke.py \
      --mailbox-key-file "$messenger_state/mailbox-key"

The smoke test verifies synthetic mail delivery, wrong-code denial, one-use code and login-token handling, session identity and logout. Run it and the server in the same network namespace. Physical-device E2EE and recovery tests are separate.

## Staged SMTP and identity

A server-only SMTP configuration can select mode smtp with a private invited_emails_file containing exact addresses. The module needs a dedicated, user-owned SMTP server with TLS (port 465 by default), smtp_host, smtp_sender and optional paired smtp_username and smtp_password_file. Never turn on the synthetic mailbox on a staged or public server. Use HTTPS and a single trusted TLS reverse proxy that sets Forwarded request addresses from the real connection. If enabling Synapse x_forwarded, overwrite inbound X-Forwarded-For at that proxy and firewall Synapse so only the proxy can connect. Otherwise per-address limits see the proxy address. Use one Synapse process for this alpha module. Its in-memory verification limit is per process.

SMTP mode defaults to invitation-only signup. An operator can opt in to public email-code signup with the [deployment command](deploy/README.md#enable-email-signup). The mailbox must receive the code before Synapse creates an account. The broker keeps a rolling 31-day aggregate table of attempt timestamps. Challenge entries and their email and IP digests expire on a 24-hour schedule, with cleanup running once per minute and at startup.

Keep the email challenge database in its own mode 0700 directory and the database and key files private and owned by the service. otp_secret_file and identity_secret_file contain distinct 32-byte values in hex. Back up identity_secret_file alongside the Synapse sign-in database. Changing this key changes email-to-Matrix-account mapping. Rotating otp_secret_file invalidates pending challenges without changing account identity. Synapse's database holds Matrix identity and login tokens. The module's SQLite database holds short-lived lookup digests and opaque Matrix localparts. Raw email, plaintext codes and sender credentials belong outside that database. Production capacity, SMTP sender permissions, audit, key recovery and device security require separate review before exposing an endpoint. See the [private beta deployment bundle](deploy/README.md) for PostgreSQL, HTTPS ingress, and backup and restore.

On the loopback server, `dev_server.py --ultra-erasure-test-account owner@example.test` enables an additional upload-removal choice for that disposable account. Use it with the normal `--state-dir` and mailbox arguments. The owner confirms the choice with a new email code from the same signed-in device. Closing the account revokes its sessions. Upload removal then deletes the owner's files and thumbnails from primary local media storage, including uploads shared with other people. Room events, peer uploads, saved copies on other devices and earlier backups have separate lifetimes. SMTP deployments reject this preview setting.

See the Synapse installation and extension guides for deployment details. [Installation](https://element-hq.github.io/synapse/latest/setup/installation.html) · [Module resources](https://element-hq.github.io/synapse/latest/modules/writing_a_module.html) · [Module API](https://github.com/element-hq/synapse/blob/v1.165.0/synapse/module_api/__init__.py#L988) · [Matrix client-server API](https://spec.matrix.org/latest/client-server-api/)
