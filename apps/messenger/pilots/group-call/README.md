# Three-person Messenger call pilot

An Android group chat with exactly three joined, verified members can start a voice or video call when its invite-only homeserver enables the group-call service. The service is disabled by default. Two-person calling uses its existing protocol.

## Joining

The starter reserves a random call ID with the in-memory roster authority. The authority binds the group room, the three current membership event IDs and a fresh epoch. Each phone checks the full roster with its Matrix SDK and verifies the encrypted invitation's actual sender. Each user explicitly approves audio, optional video, and their own network privacy choice. A phone may ask Cloudflare STUN for its public IP only when its user enables that choice. The other participants can see direct connection addresses. Some networks require TURN and cannot connect in this pilot.

Each device creates a fresh non-exportable P-256 private key and announces its public key as a strictly verified, encrypted Matrix room event. The matching homeserver seat must have been registered with that authenticated user's device and the same public key. Conflicting devices stop the negotiation. Once all three accept, each pair derives separate directional AES-GCM keys using ECDH and HKDF-SHA-256. The derivation binds the entire group roster, ephemeral keys, accepted devices, room, call ID, media type and invitation expiry. Every SDP exchange authenticates its direction and sequence. A third room member cannot decrypt or forge another pair’s SDP. The phones share one local audio/video capture across two independent DTLS-SRTP peer connections.

The in-memory authority ends the session upon a membership, encryption or join-rule event, including a fourth invitation that is later withdrawn. It checks the complete room state before allowing signaling and requires a fresh lease for all three devices. On the client, roster invalidation closes both local connections and stops the microphone/camera. A failed lease check also closes them. If one device disappears without a close signal, its server lease expires in eight seconds and the remaining phones stop on their next check.

The homeserver can see the room, participants, participating devices, call timing and opaque signaling envelope sizes. An encrypted Matrix invitation and the accepted public-key contributions remain in room history. An accepted recipient can always record or redistribute the audio or video they receive.

## Verification

Run the protocol and authority tests from the repository root.

```sh
node --test tests/messenger-group-call-pilot.test.mjs
(cd apps/messenger/pilots/group-call && PYTHONDONTWRITEBYTECODE=1 python -m unittest -v test_authority)
```

With the project's pinned Playwright and Chrome installed, run the independent three-browser fixture. It requires positive inbound RTP byte and packet counts for both of each participant's peers, for each requested media kind. It also checks one capture per participant and verifies that invalidating membership closes every connection and ends every captured track. The fixture uses synthetic microphone/camera input. Its three independent browser processes pass opaque envelopes through the Python authority over local process pipes. The final membership event invalidates that authority, and the test waits for each device to lose its lease and release capture.

```sh
node scripts/test-messenger-group-call.mjs
```

## Android and Synapse checks

`MessengerGroupSynapseTest` creates three isolated Matrix accounts on loopback Synapse. It verifies the three contact pairs, checks the encrypted invitation and each actual device acceptance, then runs the same Android session controller used in the group chat. Three Android System WebViews must receive audio RTP on all six directed links. The third person accepts only after the test confirms that nobody has opened a microphone or a peer connection. Ending one call closes the other two seats.

The separate Synapse module authenticates registered Matrix devices and checks current room membership revisions and session validity on each request. `apps/messenger/server/deploy/GROUP-CALL-PILOT.md` describes the service and loopback tests. A signed three-phone check on the intended devices and networks is still required before a public rollout.
