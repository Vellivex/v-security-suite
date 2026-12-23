# Vellivex Messenger Android contact and group checks

## What changes on this phone

* A trusted open conversation can receive Matrix identity warnings between normal refreshes. The app checks the active account, room and current participants before using a warning. Repeated warnings are combined. A warning about an existing contact code pauses trust even if the earlier key has returned. The app tries to save the warning in the encrypted session store. If storage fails, it keeps the warning in memory and retries on subsequent checks.
* Use **Contact checks** and compare the current contact code independently with the person. A matching code alone cannot establish SDK verification. A group or invitation cannot enrol someone in contact checks.
* **Review invitations** and **Add member** carry the account, direct chat, displayed name and key revision through to submission. The app checks current SDK identity, a joined encrypted pair, blocks and group permissions again. A changed selection requires a fresh review. Approval of a group link request also checks the direct contact reviewed by the admin.
* Older server-supplied names and labels no longer appear as authenticated details in the chat list or roster. A legacy group can appear as **Vellivex group**. After verification, the creator can use **Group settings → Review old group details**. Check the name and description before confirming. Members can migrate or remove their own old label under **Edit my group label**. These actions do not remove historical copies from the server or other phones.

The warning listener is limited to an open, verified chat. It ignores self, pending invitations and people outside the joined membership. The SDK may need to load membership during setup. Setup has a 1.5-second limit. Normal local comparison on refresh and fresh checks before sending continue if the listener cannot start. Updates may be delayed or missed while offline, after closing a chat or when the service withholds information. Checks and the eventual server write are separate operations.

## What would be needed for stronger guarantees

| Area | Current boundary | Required work before claiming support |
| --- | --- | --- |
| Independent identity verification | The SDK's local store and the optional manual contact lookup both depend on the same Matrix service. Neither provides independent proof of a directory's history. | Adopt a maintained, independently verifiable key directory and client with proof validation and consistency checks across independent witnesses. Test account recovery, key changes, stale data and disagreement before relying on results. |
| Membership privacy | The service processes account IDs, room membership, invitations, permissions and event references. The encrypted group profile protects the updated name and description. Private room visibility limits discovery. | Use a reviewed private-group implementation with compatible membership credentials, distribution of group keys, member removal and server routing. Replace dependencies on visible membership for invitations, capacity checks, moderation and conference admission. Plan a deliberate move to new groups with fresh keys. Older records may remain. |
| Post-quantum messaging | The bundled SDK uses Olm and Megolm. It exposes no supported post-quantum messaging session or ratchet. | Integrate a maintained, reviewed messaging library with compatible client and service support. Test authenticated device upgrades, mixed client versions, downgrade refusal, offline delivery, recovery and historical messages before migration. A transport update alone cannot provide this guarantee. |

## Implementation references

The source pin in [sources.json](../sdk/sources.json) selects Matrix Rust SDK revision `3ff03638028fd9abf58203153722b94b4293a87a`. The Android build uses the project's [peer verification patch](../sdk/peer-device-verification.patch). Relevant upstream files at that revision are `bindings/matrix-sdk-ffi/src/room/mod.rs` for room observers and invites, `bindings/matrix-sdk-ffi/src/client.rs` for room creation, `bindings/matrix-sdk-ffi/src/encryption.rs` for identity lookup, and `crates/matrix-sdk-crypto/src/types/mod.rs` for supported event encryption algorithms.

The app's optional key lookup uses `MessengerSafetyHttp.kt`. The service's [group capacity](../server/vellivex_group_capacity.py) and [conference admission](../server/vellivex_conference.py) checks depend on membership information. This implementation note is based on source inspection and functional tests. The changes have not received an independent security audit.
