# Private delivery in the Messenger alpha

A receiving device makes one mailbox for each contact. A sender who knows its delivery credentials can submit an encrypted envelope without signing into the mailbox service. The recipient signs in to collect it. Only the client can verify the encrypted sender identity, authenticate the message and apply its replay checks. Never send plaintext to this service.

## Privacy limits

The server sees the destination mailbox, ciphertext length, message identifier and delivery times. It can associate mailboxes with an account and device during provisioning or collection. The network operator or HTTPS proxy can see connection metadata, including source addresses and timing. Ordinary Matrix traffic, including any room used to exchange invitations, has its own metadata. A deposit omits the account token. This offers no guarantee against traffic correlation.

Anyone who obtains the mailbox and delivery secret can fill its queue. Use a separate read secret and share delivery credentials only through an authenticated encrypted channel. On compromise, revoke the mailbox and exchange fresh credentials. Do not reuse a retired mailbox. Do not silently route failed private sends through a Matrix room.

## Version 1 API

All routes are under `/_synapse/client/vellivex/sealed/v1/`. Use HTTPS with the exact path. POST requests need UTF-8 JSON objects with the exact fields below, a fixed content length and no query string, cookies, compression or proxy credentials. Authenticated requests use the recipient's current Matrix device bearer. For `send` and `health`, omit Authorization. Disable access logs and request capture throughout the proxy chain.

| Request | Authentication | Body fields | Successful result |
| --- | --- | --- | --- |
| GET `health` | None | None | `{"version":1}` |
| POST `provision` | Recipient | `mailbox`, `read`, `access` | `{"ok":true}` |
| POST `send` | Delivery secret | `mailbox`, `access`, `id`, `data` | `{"ok":true}` |
| POST `poll` | Recipient | `mailbox`, `read` | `messages` array of `id` and `data` pairs plus a `more` boolean |
| POST `ack` | Recipient | `mailbox`, `read`, `ids` | `{"ok":true}` |
| POST `revoke` | Recipient | `mailbox`, `read` | `{"ok":true}` |

Encode all binary fields as unpadded URL-safe base64. Generate `read` and `access` independently from 32 random bytes each. Compute `mailbox` as SHA-256 of the raw read secret. Each envelope uses a random 16-byte `id` and 32 to 65,536 bytes of encrypted `data`. On an uncertain send result, retry the identical ID and ciphertext. A repeated ID with different ciphertext returns HTTP 409 while its record exists.

A poll returns up to eight envelopes. Commit received messages and replay state locally before acknowledging. Submit 1 to 32 distinct IDs per acknowledgement. Poll again when `more` is true. A successful send indicates queue acceptance only. HTTP 404 covers unknown mailboxes and wrong credentials. Back off on HTTP 429, respecting `Retry-After`.

## Storage and expiry

An account can own up to 256 mailboxes. A mailbox can have 128 pending envelopes, an account 512 or 8 MiB, and the whole instance 4,096 or 24 MiB. Additional limits apply to requests and duplicate records.

The mailbox database stores keyed digests for the mailbox, delivery secret, owner and device. It holds no sender account field. Pending ciphertext and duplicate records expire seven days after acceptance. Acknowledgement clears the payload while retaining the ID and a keyed digest until expiry. Revocation removes queued records and blocks delayed provisioning retries for seven days. An unused mailbox expires after 90 days, with activity refreshed by polling at most once a day. A revoked Matrix session cannot collect messages. Logging out alone does not revoke the mailbox.

The service purges expired rows on startup, during requests and periodically while running. These are primary database lifetimes. Snapshots and backups need separate retention controls. Never restore old private state without checking for revoked credentials and stale log checkpoints.

## Local verification

Use the Python environment in [README.md](README.md) and run from this directory.

    python3 -IB vellivex_sealed.py --self-test
    PYTHONPATH=.:tests python3 -B -m unittest discover -s tests -p 'test_sealed*.py' -v

The self-test uses temporary state, a synthetic Matrix peer, loopback TCP and a Unix socket. A restricted test environment may use `--self-test-loopback` for TCP alone. A Unix deployment still needs the full test. The integration suite starts a local Synapse instance with disposable accounts and tests logout and device isolation. The optional `tests/sealed_synthetic.py` harness starts two local accounts for a trusted test executable and provides short-lived credentials only to its child process. Never point these tests at a production server.

Run one service process with its own user, a private mode 0700 state directory and read-only code. Initialize empty state once with `--init`. Use a private Unix socket behind an HTTPS proxy in production. Keep Matrix authentication restricted to a fixed loopback endpoint on the same host. The optional `--directory` switch adds the key log. A signed log alone does not provide independent witnessing.
