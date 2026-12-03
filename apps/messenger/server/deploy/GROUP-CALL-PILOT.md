# Three-person group call pilot

The optional Synapse module authorizes opaque call signalling for three members of an encrypted, invite-only Matrix room. The Android client must verify room membership and Matrix device trust, authenticate the invite and ephemeral keys through verified encrypted Matrix messages, and obtain explicit local consent before enabling a microphone or camera. The server handles admission and revocation. Media travels directly between the participating phones.

## Run on loopback

Use the server's pinned Python environment. From `apps/messenger/server`, run the isolated Matrix integration or start its synthetic homeserver.

```sh
PYTHONPATH=.:tests python -m unittest discover -s tests -p 'test_group_calls*.py'
python dev_server.py --state-dir /tmp/vellivex-group-call-pilot --port 8008 --mailbox-port 8025 --group-call-pilot
```

The default development and production configurations keep the module disabled. The module class is `vellivex_group_calls.GroupCallRelay` and accepts an empty configuration object. A staged installation must use the matching module source and a single Synapse process on the repository's pinned Synapse version. The authority reads Synapse's native room-state delta stream and device tables. Validate those read paths when upgrading Synapse. Any later production release must first preserve the existing server configuration and its encrypted backup, enable this class explicitly, and review the seven individual client paths for ingress. No database migration is required.

## Client contract

Every operation uses JSON POST under `/_synapse/client/vellivex/group-call/v1/` with a native Matrix device bearer token. The signed-in device must have uploaded its Ed25519 and Curve25519 keys. The response disables caching. Call IDs encode 16 random bytes in unpadded base64url.

| Path | Fields | Successful response |
| --- | --- | --- |
| capabilities | Empty object | `{"version":1,"maxMembers":3,"inviteStatus":true}` |
| create | `id, room, users` with exactly three distinct local accounts including the caller | `{"binding":[room, epoch, [[user, joinEventId], ...]]}` with members sorted by account |
| accept | `id, key` with an uncompressed 65-byte P-256 public key in unpadded base64url | Empty object |
| lease | `id, status: true, binding, caller` from the original invitation | `{"ringing":true}` while this exact group is ringing for the requesting member. This read leaves seat and expiry state untouched. |
| lease | `id` | `binding` and sorted `devices` rows of `[user, device, publicKey]` for participants who accepted |
| send | `id, to, data` with one opaque unpadded base64url envelope | Empty object |
| poll | `id, from, after` with a per-sender nonnegative sequence cursor | `{"events":[{"seq":1,"data":"..."}]}` with at most one event |
| end | `id`, with optional `epoch` from the invitation | Empty object |

Every accepted device renews its lease every two seconds. A ring expires after 90 seconds. An eight-second lapse by any admitted participant in a full call ends the entire call. Calls expire after one hour. The upper limits are six active calls, one pending or active call per user, three distinct signals per directed pair and 128 KiB of encoded ciphertext per signal. Duplicate sends are idempotent. Polls return immediately. The module also caps requests per minute by user, network address and across the instance.

The server rechecks changed membership and room policy, registered device keys, native token validity and account eligibility before handing out roster or queue contents. Changing membership, including a fourth invitation that was immediately withdrawn, invalidates the original call. Logging out, changing device keys, losing a lease or restarting Synapse closes the session. The clients must stop their local media on loss of a valid lease and start a fresh call to negotiate again. A client with a refreshed or replaced token may need to rejoin with fresh consent. An invited participant may end a pending call from their own account before accepting. Once accepted, only their bound device session can act for that seat.

HTTP 400 indicates malformed input or a cursor beyond the stream. HTTP 401 indicates missing or expired Matrix authentication. HTTP 403 indicates a denied or revoked seat. HTTP 404 indicates an unknown, expired or ended call. HTTP 409 indicates a busy seat or duplicate call. HTTP 413 and 429 indicate size and capacity limits. The client stops media if authority is lost. No call identifiers, signals or new account mappings are written to application storage.
