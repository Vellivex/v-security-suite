package com.vellivex.messenger

import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.EventEncryptionInfo
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.ToDeviceMessage
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode

class MessengerConferenceProofTest {
    private val room = "!conference:fixture.test"
    private val alice = ConferenceDevice("@a:fixture.test", "A")
    private val bob = ConferenceDevice("@b:fixture.test", "B")
    private val stranger = ConferenceDevice("@c:fixture.test", "C")
    private fun ConferenceDevice.target() = user to device
    private data class Packet(val sender: ConferenceDevice, val type: String, val to: Set<ConferenceDevice>, val raw: String)

    private inner class Fixture(private val scope: CoroutineScope) : AutoCloseable {
        var epoch = "RM_one"
        var clock = 0L
        var available = true
        var beforeLease: () -> Unit = {}
        val sids = linkedMapOf(alice to "PA_a", bob to "PA_b")
        val leases = mutableMapOf<ConferenceDevice, Int>()
        val sent = mutableListOf<Packet>()
        val received = Channel<Pair<ConferenceDevice, JSONObject>>(64)
        val clients = mutableMapOf<ConferenceDevice, MessengerConferenceProof>()
        val listeners = mutableMapOf<ConferenceDevice, (String, ConferenceDevice, String) -> Unit>()
        var intercept: (Packet) -> Boolean = { false }
        var beforeSeal: () -> Unit = {}
        var reject = emptySet<ConferenceDevice>()
        private var next = 0
        private val packets = mutableMapOf<Triple<ConferenceDevice, ConferenceDevice, Int>, String>()
        private fun protection(id: ConferenceDevice) = object : ConferenceKeyProtection {
            override suspend fun send(peer: ConferenceDevice, content: JSONObject, post: suspend (JSONObject) -> Boolean): Boolean {
                beforeSeal()
                if (peer in reject) return false
                val ref = ++next
                packets[Triple(id, peer, ref)] = content.toString()
                return post(JSONObject().put("reference", ref))
            }
            override suspend fun open(peer: ConferenceDevice, packet: JSONObject): JSONObject? =
                packets.remove(Triple(peer, id, packet.getInt("reference")))?.let { JSONObject(it) }
        }

        fun attach(id: ConferenceDevice, activity: ConferenceActivity? = null,
            permitted: () -> Boolean = { true }): MessengerConferenceProof {
            val transport = object : ConferenceProofTransport {
                override val local = id
                override fun listen(receive: (String, ConferenceDevice, String) -> Unit): AutoCloseable {
                    listeners[id] = receive
                    return AutoCloseable { listeners.remove(id) }
                }

                override suspend fun send(type: String, recipients: Set<ConferenceDevice>, content: JSONObject): Set<ConferenceDevice> {
                    val packet = Packet(id, type, recipients, content.toString())
                    sent.add(packet)
                    if (!intercept(packet)) recipients.forEach { listeners[it]?.invoke(type, id, packet.raw) }
                    return recipients.filterNot { it in listeners }.toSet()
                }
            }
            val proof = MessengerConferenceProof(transport, room, {
                leases[id] = (leases[id] ?: 0) + 1
                beforeLease()
                check(available)
                JSONObject().put("epoch", epoch).put("devices", JSONArray().apply {
                    sids.forEach { (device, sid) ->
                        put(JSONArray().put(device.user).put(device.device).put(sid).put("member-" + device.device))
                    }
                })
            }, scope, protection(id), attemptMs = 150L, rosterRetryMs = 1L, now = { clock }, permitted = permitted)
            clients[id] = proof
            proof.start(activity) { user, device, key -> received.trySend(ConferenceDevice(user, device) to key) }
            return proof
        }

        suspend fun pump() { repeat(24) { yield() } }
        fun mediaPackets() = sent.filter { it.type == CONFERENCE_PROTECTED_KEY }
        override fun close() = clients.values.forEach { it.close() }
    }

    private fun key(sender: ConferenceDevice, index: Int = 3): JSONObject {
        val data = JSONObject().put("index", index).put("key", Base64.getEncoder().encodeToString(ByteArray(16) { index.toByte() }))
        val member = "member-" + sender.device
        return JSONObject().put("room_id", room).put("member_id", member).put("keys", data).put("media_key", data)
            .put("member", JSONObject().put("claimed_device_id", sender.device).put("id", member))
    }

    @Test fun quickLostRosterReadUsesTheFreshMembershipAndKeepsTheOriginalDeadline() = runBlocking<Unit> {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            assertTrue(bob.user in requireNotNull(a.audience()).seats)
            f.clock += 510
            f.beforeLease = {
                if (f.leases[alice] == 2) {
                    f.sids.remove(bob)
                    throw java.net.SocketException()
                }
            }
            assertEquals(setOf(alice.user), requireNotNull(a.audience()).seats.keys)
            assertEquals(3, f.leases[alice])
            f.clock += 510
            f.beforeLease = {
                if (f.leases[alice] == 4) throw java.io.EOFException()
                f.clock += 2_001
            }
            assertNull(a.audience())
            assertEquals(5, f.leases[alice])
        }
    }

    @Test fun missingPermissionOrSlowFailureCannotRetryARosterLookup() = runBlocking<Unit> {
        for (revoked in listOf(false, true)) {
            Fixture(this).use { f ->
                var permitted = true
                val a = f.attach(alice, permitted = { permitted })
                f.beforeLease = {
                    if (revoked) permitted = false else f.clock += 1_001
                    throw java.io.EOFException()
                }
                assertNull(a.audience())
                assertEquals(1, f.leases[alice])
            }
        }
    }

    @Test fun strictlyVerifiedNativeMetadataIsRequired() {
        val info = EventEncryptionInfo(alice.user, alice.device, "test-curve-key", null, ShieldState.None, ShieldState.None)
        fun sender(i: EventEncryptionInfo?, outer: String = alice.user) =
            attestedConferenceSender(ToDeviceMessage(CONFERENCE_MEDIA_KEY, outer, "{}", i))
        assertEquals(alice, sender(info))
        assertNull(sender(null))
        assertNull(sender(info, bob.user))
        assertNull(sender(info.copy(senderDeviceId = "*")))
        assertNull(sender(info.copy(senderCurve25519Key = null)))
        assertNull(sender(info.copy(shieldStateStrict = ShieldState.Red(TimelineEventShieldStateCode.UNVERIFIED_IDENTITY))))
        val unverified = ShieldState.Red(TimelineEventShieldStateCode.UNVERIFIED_IDENTITY)
        val first = info.copy(shieldStateStrict = unverified)
        fun accepted(i: EventEncryptionInfo) = attestedConferenceSender(
            ToDeviceMessage(CONFERENCE_PROTECTED_KEY, alice.user, "{}", i)) { it == alice }
        assertEquals(alice, accepted(first))
        assertNull(accepted(first.copy(senderDeviceId = "REPLACED")))
        assertNull(accepted(first.copy(shieldState = unverified)))
        assertNull(accepted(first.copy(senderCurve25519Key = null)))
    }

    @Test fun bothCurrentDevicesProvePossessionBeforeASenderKeyIsDelivered() = runBlocking {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            f.attach(bob)
            assertTrue(a.sendKeys(setOf(bob.target()), key(alice)))
            val (source, content) = withTimeout(1500) { f.received.receive() }
            assertEquals(alice, source)
            assertEquals(key(alice).toString(), content.toString())
            assertEquals(2, f.sent.count { it.type.endsWith(".challenge.v2") })
            assertEquals(2, f.sent.count { it.type.endsWith(".response.v2") })
            assertEquals(1, f.mediaPackets().size)
            assertEquals(mapOf(alice to 1, bob to 1), f.leases)
            assertFalse(content.has("com.vellivex.conference.binding.v1"))
            assertTrue(f.sent.none { it.type == CONFERENCE_MEDIA_KEY || it.raw.contains("media_key") })
            assertTrue(f.mediaPackets().single().raw.contains("packet"))
        }
    }

    @Test fun twentyActiveEndpointsExchangeVerifiedKeysWithoutAdmittingAChatSpectator() = runBlocking {
        Fixture(this).use { f ->
            val audience = (1..18).map { ConferenceDevice("@member-$it:fixture.test", "M$it") } + bob
            audience.forEach { peer -> f.sids[peer] = "PA-" + peer.device }
            val a = f.attach(alice)
            audience.forEach { f.attach(it) }
            val targets = audience.map { it.target() }.toSet()
            assertTrue(a.sendKeysWithFailures(targets, key(alice)).isEmpty())
            repeat(19) { assertEquals(alice, withTimeout(2000) { f.received.receive() }.first) }
            assertEquals(targets, f.mediaPackets().map { it.to.single().target() }.toSet())
            assertEquals(19, f.mediaPackets().map { it.raw }.distinct().size)
            assertEquals(20, f.leases.size)
            assertTrue(f.leases.values.all { it == 1 })
            assertFalse(a.sendKeys(targets + stranger.target(), key(alice)))
            assertEquals(19, f.mediaPackets().size)
            f.clock += 30_001
            assertTrue(a.authorize(setOf(bob.target())))
            assertEquals(2, f.sent.count {
                it.type.endsWith(".challenge.v2") && it.sender == alice && bob in it.to
            })
        }
    }

    @Test fun sessionFailureAndMembershipChangeDuringSealNeverSendBareKeys() = runBlocking {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            f.attach(bob)
            f.reject = setOf(bob)
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice)))
            f.reject = emptySet()
            f.beforeSeal = { f.clock += 510; f.sids[bob] = "PA_new" }
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice)))
            assertTrue(f.mediaPackets().isEmpty())
            assertTrue(f.sent.none { it.type == CONFERENCE_MEDIA_KEY || it.raw.contains("media_key") })
            assertTrue(f.received.tryReceive().isFailure)
        }
    }

    @Test fun absentWildcardAndReplacedDevicesGetNoKeysWhileLiveParticipantsContinue() = runBlocking {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            f.attach(bob)
            assertFalse(a.sendKeys(setOf(bob.user to "*"), key(alice)))
            assertFalse(a.sendKeys(setOf(alice.target()), key(alice)))
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice).put("member_id", "member-B")))
            assertEquals(setOf(stranger.target()), a.sendKeysWithFailures(setOf(bob.target(), stranger.target()), key(alice)))
            withTimeout(1500) { f.received.receive() }
            assertTrue(f.mediaPackets().all { it.to == setOf(bob) })
            val old = f.mediaPackets().single()
            f.clock += 501
            f.sids[bob] = "PA_reconnected"
            f.listeners.getValue(bob)(old.type, old.sender, old.raw)
            f.pump()
            assertTrue(f.received.tryReceive().isFailure)
            assertTrue(a.sendKeys(setOf(bob.target()), key(alice, 4)))
            assertEquals(4, withTimeout(1500) { f.received.receive() }.second.getJSONObject("media_key").getInt("index"))
            assertEquals(2, f.sent.count { it.type.endsWith(".challenge.v2") && it.sender == alice })
        }
    }

    @Test fun spoofedResponsesAndLostAdmissionCannotReleaseKeys() = runBlocking {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            f.attach(bob)
            f.intercept = { packet ->
                if (packet.type.endsWith(".response.v2") && packet.sender == bob) {
                    f.listeners.getValue(alice)(packet.type, stranger, packet.raw)
                    val wrong = JSONObject(packet.raw).put("nonce", "wrong")
                    f.listeners.getValue(alice)(packet.type, bob, wrong.toString())
                    true
                } else false
            }
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice)))
            assertTrue(f.mediaPackets().isEmpty())
            f.intercept = { packet ->
                if (packet.type.endsWith(".response.v2") && packet.sender == bob) {
                    f.sids.remove(bob)
                    f.clock += 501
                }
                false
            }
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice)))
            assertTrue(f.mediaPackets().isEmpty())
            f.available = false
            f.clock += 501
            assertFalse(a.authorize(setOf(bob.target())))
        }
    }

    @Test fun wrongRoomBareKeysAndRetiredEpochsAreIgnoredWithoutClosingTheCall() = runBlocking {
        Fixture(this).use { f ->
            val a = f.attach(alice)
            f.attach(bob)
            assertTrue(a.sendKeys(setOf(bob.target()), key(alice)))
            withTimeout(1500) { f.received.receive() }
            val valid = f.mediaPackets().single()
            val deliver = f.listeners.getValue(bob)
            repeat(150) {
                deliver(valid.type, valid.sender, JSONObject(valid.raw).put("room_id", "!unrelated:fixture.test").toString())
            }
            deliver(valid.type, stranger, valid.raw)
            deliver(valid.type, alice, key(alice).toString())
            deliver(CONFERENCE_MEDIA_KEY, alice, key(alice).toString())
            deliver(valid.type, alice, valid.raw)
            f.pump()
            assertTrue(f.received.tryReceive().isFailure)
            f.epoch = "RM_new"
            f.clock += 501
            deliver(valid.type, alice, valid.raw)
            f.pump()
            assertTrue(f.received.tryReceive().isFailure)
            assertTrue(a.sendKeys(setOf(bob.target()), key(alice, 5)))
            assertEquals(5, withTimeout(1500) { f.received.receive() }.second.getJSONObject("media_key").getInt("index"))
            a.close()
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice, 6)))
        }
    }

    @Test fun gesturesReachNineteenProvenPeersWithoutAnOrdinaryRoomEventOrMediaKey() = runBlocking {
        Fixture(this).use { f ->
            val source = ConferenceActivity(alice.user)
            val remote = ((1..18).map { ConferenceDevice("@member-$it:fixture.test", "M$it") } + bob)
                .associateWith { ConferenceActivity(it.user) }
            remote.keys.forEach { device -> f.sids[device] = "PA-" + device.device }
            val a = f.attach(alice, source)
            remote.forEach { (id, panel) -> panel.update(f.attach(id, panel).audience()) }
            source.update(a.audience())
            check(source.request("up"))
            val command = source.outgoing.tryReceive().getOrThrow()
            val sent = a.sendGesture(command)
            source.complete(command, sent)
            assertEquals(19, sent)
            withTimeout(2_000) {
                while (remote.values.any { it.state.value.hands != listOf(alice.user) }) yield()
            }
            val packet = f.sent.single { it.type == CONFERENCE_GESTURE }
            assertEquals(remote.keys, packet.to)
            assertFalse(packet.raw.contains("media_key"))
            assertFalse(packet.raw.contains("nonce"))
            assertTrue(f.mediaPackets().isEmpty())
            assertTrue(f.received.tryReceive().isFailure)
            assertTrue(f.leases.values.all { it == 1 })
            source.close()
            remote.values.forEach { it.close() }
        }
    }

    @Test fun gesturesRejectImpersonationReplacementExpiredEventsAndReplays() = runBlocking {
        Fixture(this).use { f ->
            val remote = ConferenceActivity(bob.user, now = { f.clock })
            val a = f.attach(alice)
            val b = f.attach(bob, remote)
            remote.update(b.audience())
            val command = ConferenceCommand(requireNotNull(a.audience()), ConferenceGesture("heart", 1, System.currentTimeMillis()))
            assertEquals(1, a.sendGesture(command))
            withTimeout(1_500) { while (remote.state.value.reactions[alice.user] == null) yield() }
            val packet = f.sent.single { it.type == CONFERENCE_GESTURE }
            f.clock += 3_001
            remote.tick()
            fun inject(sender: ConferenceDevice, message: String) = f.listeners.getValue(bob)(packet.type, sender, message)
            inject(alice, packet.raw)
            inject(stranger, JSONObject(packet.raw).put("sequence", 2).toString())
            f.pump()
            assertTrue(remote.state.value.reactions.isEmpty())
            inject(alice, JSONObject(packet.raw).put("sequence", 3).put("sent_at", 100).toString())
            inject(alice, JSONObject(packet.raw).put("sequence", 4).put("room_id", "!other:fixture.test").toString())
            f.pump()
            assertTrue(remote.state.value.reactions.isEmpty())
            f.clock += 501
            f.sids[bob] = "new-seat"
            remote.update(b.audience())
            inject(alice, JSONObject(packet.raw).put("sequence", 5).toString())
            f.pump()
            assertTrue(remote.state.value.reactions.isEmpty())
            assertEquals(0, a.sendGesture(command))
            remote.close()
        }
    }

    @Test fun leavingDuringProofRevokesTheCachedLeaseImmediatelyForKeysAndGestures() = runBlocking {
        Fixture(this).use { f ->
            var allowed = true
            val a = f.attach(alice, permitted = { allowed })
            f.attach(bob)
            val seats = requireNotNull(a.audience())
            f.intercept = { packet ->
                if (packet.sender == bob && packet.type.endsWith(".response.v2")) allowed = false
                false
            }
            assertFalse(a.sendKeys(setOf(bob.target()), key(alice)))
            assertNull(a.audience())
            assertEquals(0, a.sendGesture(ConferenceCommand(seats, ConferenceGesture("up", 1, System.currentTimeMillis()))))
            assertTrue(f.mediaPackets().isEmpty())
            assertTrue(f.sent.none { it.type == CONFERENCE_GESTURE })
        }
    }
}
