# Private group calls on the existing Stockholm trial

Private group calls use a new, random invitation for each call. Only people asking to join give the server the call identifier. The server authenticates their accounts, tokens, signed devices and active seats. It can see these callers, timing, traffic and IP addresses. It does not receive the private chat ID, group name, list of invitees or complete chat roster. Timing and participating accounts may still suggest a group. Existing Matrix groups retain their earlier metadata.

A leaked invitation can allow another signed-in device to request a media seat during its lifetime. Treat it as a secret. Clients stop on an unknown attendee and release no media keys to that device. Joining uses a fresh automatic session for each active device pair. Only people who join can receive protected media keys. The server rechecks signed devices and expires the entire call after one hour. Local roster changes require a new call.

## Verify before installation

1. Use the pinned Messenger server environment. From this folder run `PYTHONPATH=.:tests python3 -m unittest discover -s tests -p 'test_group_calls*.py' -v`. Confirm the existing 100-member group, 20-sender conference media and Android private call tests have passed on the candidate.
2. Confirm the Stockholm trial remains authorised, running, within its existing independently enforced spending and data limits, with a single Synapse process. Verify the encrypted backup and recovery check, an idle service with no active calls, and the expected installed source and configuration. Keep the previous module and configuration available for rollback. Do not override local changes.
3. Verify the installed authenticated Caddy routes for the conference devices POST and the stable Matrix RTC token POST already reach this conference service. Check logging excludes request bodies, tokens and call identifiers. Keep all existing firewall, quota and withdrawal controls unchanged.

## Install and check

1. Install only the reviewed `vellivex_conference.py` over its matching earlier module. Under the existing `vellivex_group_calls.GroupCallRelay` module's `config.conference` set the single Boolean `private_invites` to `true`. Existing fields must include `volatile_membership: true`, `max_rooms: 1`, `service_url: https://messenger.vellivex.com` and `sfu_url: wss://messenger.vellivex.com`. Preserve all other settings. No database, ports, extra rooms, quota grants or providers are needed.
2. Validate the configuration and restart only the affected Synapse service in the maintenance window. Check ordinary chat and call health. An authenticated capabilities POST must report `matrixrtc-volatile-v1`, `maxParticipants: 20`, and `privateInvites: direct-v1`. Verify anonymous and malformed requests are denied.
3. With synthetic accounts, join the same encrypted private invitation from two updated Android phones, including across networks. Confirm protected two-way audio and video, late join, decline, departure, fresh keys on rejoin and call closure after a membership change. Verify no private group Matrix room is created and no earlier contacts' sessions are reset. Use the isolated tests for capacity.

On a failure, stop admitting private test calls. After checking for active calls restore the exact saved module and configuration, restart the affected service, verify the capability is absent, and recheck ordinary chat and calls. Retain the traffic meter and its original expiry through rollback.
