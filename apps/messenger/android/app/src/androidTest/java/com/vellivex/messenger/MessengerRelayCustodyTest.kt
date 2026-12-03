package com.vellivex.messenger

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerRelayCustodyTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val start = 1_900_000_000_000L
    // Structural fixture. Only the offline Vault authenticates and decrypts real VCMESSAGE2 messages.
    private fun fixture(id: Int = 1): String {
        fun b64(n: Int) = Base64.getEncoder().encodeToString(ByteArray(n) { (it + id).toByte() })
        return JSONObject().put("type", "VCMESSAGE2").put("id", id.toString(16).padStart(32, '0'))
            .put("from", b64(32)).put("to", b64(32)).put("iv", b64(12)).put("wrapped", b64(384))
            .put("cipher", b64(128)).put("signature", b64(64)).toString()
    }
    private fun transmit(frame: NearbyFrame.Relay): NearbyFrame.Relay {
        val out = ByteArrayOutputStream()
        writeNearbyFrame(DataOutputStream(out), frame, true)
        return readNearbyFrame(DataInputStream(out.toByteArray().inputStream()), true) as NearbyFrame.Relay
    }

    @Test fun fourIndependentEncryptedQueuesRelayAcrossThreeVerifiedSessions() {
        val root = UUID.randomUUID().toString()
        fun device(i: Int) = MessengerRelayStore(app, "test-$root-$i", allowed = { true }, clock = { start })
        val supplied = InstrumentationRegistry.getArguments().getString("messengerSyntheticRelay")
        val input = supplied?.let { encoded ->
            require(encoded.length < 32768)
            Base64.getUrlDecoder().decode(encoded).decodeToString()
        } ?: fixture()
        val original = RelayParcel.originate(input, start)
        try {
            for (i in 0..3) { assertFalse(device(i).configured()); device(i).enable() }
            assertTrue(device(0).keep(original))
            for (hop in 1..3) {
                val sender = NearbyRelayWire(); val receiver = NearbyRelayWire()
                sender.verified("peer-$hop", true); receiver.verified("peer-${hop - 1}", true)
                sender.receive(transmit(receiver.enable(true).single() as NearbyFrame.Relay))
                receiver.receive(transmit(sender.enable(true).single() as NearbyFrame.Relay))
                val sealed = device(hop - 1).get(original.id)
                val frame = requireNotNull(sender.send(sealed.onward(start)))
                receiver.receive(transmit(frame))
                assertNull(sender.receipt)
                assertTrue(device(hop).items().isEmpty())
                val offer = requireNotNull(receiver.offer)
                val arrived = RelayParcel.parse(offer.envelope, start)
                assertEquals(3 - hop, arrived.remaining)
                assertTrue(device(hop).keep(arrived))
                assertFalse(device(hop).keep(arrived))
                sender.receive(transmit(requireNotNull(receiver.answer(offer, true))))
                assertEquals(NearbyRelayReceipt(frame.token, true), sender.receipt)
                assertEquals(original.id, device(hop).get(original.id).id)
            }
            val last = device(3).get(original.id)
            assertThrows(IllegalArgumentException::class.java) { last.onward(start) }
            assertEquals(original.sealed, last.sealed)
            val qr = MessengerCipherRelay.inspect(last.sealed)
            assertEquals(MessengerCipherRelay.inspect(original.sealed).frames, qr.frames)
            val collector = MessengerCipherRelay.Collector()
            val received = checkNotNull(qr.frames.reversed().mapIndexed { index, text -> collector.add(text, index.toLong()) }.last())
            if (supplied != null) {
                val result = Base64.getUrlEncoder().withoutPadding().encodeToString(received.text.encodeToByteArray())
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("messengerSyntheticRelayOutput", result) })
            }
        } finally { for (i in 0..3) assertTrue(device(i).clear()) }
    }

    @Test fun ciphertextIsPrivateTamperDetectedAndCleanupWorksAfterLosingEligibility() {
        val ns = "test-" + UUID.randomUUID()
        var allowed = true
        val store = MessengerRelayStore(app, ns, { allowed }, { start })
        val parcel = RelayParcel.originate(fixture(), start)
        val file = File(app.noBackupFilesDir, "messenger-nearby-custody-$ns")
        try {
            assertThrows(IllegalStateException::class.java) { store.keep(parcel) }
            store.enable(); store.keep(parcel)
            val bytes = file.readBytes()
            assertFalse(bytes.decodeToString().contains("VCMESSAGE2"))
            assertFalse(bytes.decodeToString().contains(parcel.recipient))
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            file.writeBytes(bytes)
            assertTrue(runCatching { store.items() }.isFailure)
            allowed = false
            assertTrue(runCatching { store.get(parcel.id) }.isFailure)
            assertTrue(store.clear())
            assertFalse(file.exists())
        } finally { store.clear() }
    }

    @Test fun wallClockRollbackCannotExtendCustodyDuringSameBoot() {
        val ns = "test-" + UUID.randomUUID()
        var tick = 1_000L
        var wall = start
        val store = MessengerRelayStore(app, ns, { true }, { wall }, { tick }, { 7 })
        try {
            store.enable()
            store.keep(RelayParcel.originate(fixture(), wall))
            tick += RELAY_TTL
            wall -= 2 * RELAY_TTL
            assertTrue(store.items().isEmpty())
        } finally { store.clear() }
    }

    @Test fun limitsTombstonesAndExpiryApplyAcrossReopen() {
        val ns = "test-" + UUID.randomUUID()
        var clock = start
        fun reopen() = MessengerRelayStore(app, ns, { true }, { clock })
        try {
            reopen().enable()
            val first = RelayParcel.originate(fixture(), clock)
            reopen().keep(first)
            for (i in 2..RELAY_CAPACITY) reopen().keep(RelayParcel.originate(fixture(i), clock))
            assertTrue(runCatching { reopen().keep(RelayParcel.originate(fixture(20), clock)) }.isFailure)
            reopen().remove(first.id)
            assertTrue(runCatching { reopen().keep(first) }.isFailure)
            assertTrue(runCatching { RelayParcel.originate("ordinary text", clock) }.isFailure)
            assertTrue(runCatching { RelayParcel.parse(first.wire(), clock) }.isFailure)
            val wire = first.onward(clock)
            clock += RELAY_TTL
            assertTrue(reopen().items().isEmpty())
            assertTrue(runCatching { RelayParcel.parse(wire, clock) }.isFailure)
        } finally { reopen().clear() }
    }
}
