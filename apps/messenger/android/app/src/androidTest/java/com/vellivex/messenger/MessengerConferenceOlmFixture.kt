package com.vellivex.messenger

import android.content.Context
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import uniffi.matrix_sdk_crypto.CollectStrategy
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement

/** Two independently SAS-verified clients use actual encrypted Olm to-device transport.
 * The loopback homeserver handles all cryptography traffic; SFU presence is a test input here.
 * Call after closing these two non-default fixture repositories so each store has one owner. */
internal suspend fun exerciseNativeConferenceProof(
    context: Context, origin: String, room: String, first: String, second: String
) {
    withRestoredConferenceClient(context, origin, first) { alice ->
        withRestoredConferenceClient(context, origin, second) { carol ->
            for ((self, remote) in listOf(alice to carol, carol to alice)) {
                self.encryption().use { encryption ->
                    encryption.userIdentity(remote.userId(), false).use { identity ->
                        assertTrue("Restored device lost its verified contact", identity?.isVerified() == true &&
                            !identity.hasVerificationViolation())
                    }
                }
            }
            val a = ConferenceDevice(alice.userId(), alice.deviceId())
            val c = ConferenceDevice(carol.userId(), carol.deviceId())
            // These two admitted seats are a synthetic lease; the native SDK and sessions are real.
            val lease = JSONObject().put("epoch", "RM_fixture").put("devices", JSONArray().apply {
                put(JSONArray().put(a.user).put(a.device).put("PA_1").put("member-1"))
                put(JSONArray().put(c.user).put(c.device).put("PA_2").put("member-2"))
            })
            coroutineScope {
                val results = Channel<Pair<ConferenceDevice, JSONObject>>(4)
                MessengerConferenceProof(alice, room, { lease }, this).use { sender ->
                    MessengerConferenceProof(carol, room, { lease }, this).use { listener ->
                        sender.start { account, device, content -> results.trySend(ConferenceDevice(account, device) to content) }
                        val activity = ConferenceActivity(c.user)
                        listener.start(activity) { account, device, content -> results.trySend(ConferenceDevice(account, device) to content) }
                        val transfers = listOf(Triple(sender, a, c), Triple(listener, c, a))
                        for ((index, transfer) in transfers.withIndex()) {
                            val (from, owner, to) = transfer
                            val member = "member-" + (index + 1)
                            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
                            val body = JSONObject().put("room_id", room).put("member_id", member)
                                .put("member", JSONObject().put("id", member).put("claimed_device_id", owner.device))
                                .put("media_key", JSONObject().put("key", key).put("index", index))
                            assertTrue("Verified native device did not authorise the admitted peer",
                                from.sendKeys(setOf(to.user to to.device), body))
                            val (attested, received) = withTimeout(30_000) { results.receive() }
                            assertEquals(owner, attested)
                            assertEquals(index, received.getJSONObject("media_key").getInt("index"))
                            // Never print a sender key, even when a test comparison fails.
                            assertTrue("Olm did not deliver the matching synthetic key",
                                key == received.getJSONObject("media_key").getString("key"))
                            assertFalse(received.has("com.vellivex.conference.binding.v1"))
                        }
                        activity.use { panel ->
                            panel.update(listener.audience())
                            val audience = requireNotNull(sender.audience())
                            for ((index, code) in listOf("up", "down", "clap").withIndex()) {
                                val event = ConferenceGesture(code, index + 1, System.currentTimeMillis())
                                assertEquals(1, sender.sendGesture(ConferenceCommand(audience, event)))
                                withTimeout(20_000) {
                                    panel.state.first { state ->
                                        when (code) {
                                            "up" -> a.user in state.hands
                                            "down" -> state.hands.isEmpty()
                                            else -> state.reactions[a.user] == "👏"
                                        }
                                    }
                                }
                            }
                            assertTrue("A gesture reached the media-key callback", results.tryReceive().isFailure)
                        }
                    }
                }
                results.close()
            }
        }
    }
}

private suspend fun <T> withRestoredConferenceClient(
    context: Context, origin: String, namespace: String, action: suspend (Client) -> T
): T {
    val sessions = MessengerSessionStore(context, namespace)
    val stored = checkNotNull(sessions.read())
    try {
        check(stored.recoveryConfirmed && sessions.hasSdkStore(stored))
        check(stored.session.homeserverUrl.trimEnd('/') == origin.trimEnd('/'))
        val path = sessions.sdkDirectory(stored).absolutePath
        val client = SqliteStoreBuilder(path, path).use { builder ->
            builder.key(stored.storeKey).use { sqlite ->
                ClientBuilder().use { root ->
                    root.homeserverUrl(origin).disableWellKnownLookup(true).sqliteStore(sqlite)
                        .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.NATIVE)
                        .roomKeyRecipientStrategy(CollectStrategy.ONLY_TRUSTED_DEVICES)
                        .decryptionSettings(DecryptionSettings(TrustRequirement.CROSS_SIGNED)).use { it.build() }
                }
            }
        }
        return client.use {
            it.restoreSession(stored.session)
            it.syncService().use { builder ->
                builder.finish().use { sync ->
                    sync.start()
                    try { action(client) } finally { sync.stop() }
                }
            }
        }
    } finally {
        stored.storeKey.fill(0)
    }
}
