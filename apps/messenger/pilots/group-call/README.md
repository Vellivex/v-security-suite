# Three-person Messenger call pilot

This local prototype exercises a voice or video mesh for one encrypted, invite-only Matrix room with exactly three joined, verified members. It has no Android entry point, configured homeserver route, production deployment, or paid service dependency. The existing two-person call flow remains the shipping candidate.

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

## Integration status

The pilot uses synthetic, authenticated-room and device-binding inputs. The Android client must source event sender and strict verification status from the encrypted Matrix timeline, check each member's verified devices, show the complete roster and solicit device-local permissions. A homeserver adapter must authenticate Matrix tokens, validate local accounts/devices, rate-limit requests, supply bounded opaque queues, and register the Synapse membership invalidation callback for the single-process authority. The pairing identifier, accepted ECDH public key and bound homeserver device must agree in both channels. Mapping those inputs and testing a signed build on three independently verified devices are still required before enabling group calls. App Lock, backgrounding, renderer termination and emergency erasure must terminate the session on that device and propagate the loss to its two peers.
