package com.vellivex.messenger

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID

internal sealed interface NearbyFrame {
    data object Ready : NearbyFrame
    data class Text(val id: UUID, val text: String) : NearbyFrame
    data class Ack(val id: UUID) : NearbyFrame
    sealed interface Relay : NearbyFrame
    data class RelayMode(val enabled: Boolean) : Relay
    data class RelayParcelOffer(val token: UUID, val envelope: String) : Relay {
        override fun toString() = "RelayParcelOffer(redacted)"
    }
    data class RelayAnswer(val token: UUID, val accepted: Boolean) : Relay
}

internal const val nearbyTextLimit = 4096
private const val messageLimit = 100
// Kind, UUID and unsigned two-byte length are included in the 26-KiB wire bound.
internal const val nearbyRelayEnvelopeLimit = 26 * 1024 - 19

internal fun writeNearbyFrame(out: DataOutputStream, frame: NearbyFrame, relayNegotiated: Boolean = false) {
    require(frame !is NearbyFrame.Relay || relayNegotiated)
    fun id(value: UUID) { out.writeLong(value.mostSignificantBits); out.writeLong(value.leastSignificantBits) }
    when (frame) {
        NearbyFrame.Ready -> out.writeByte(1)
        is NearbyFrame.Text -> {
            val bytes = frame.text.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..nearbyTextLimit)
            out.writeByte(2); id(frame.id); out.writeShort(bytes.size); out.write(bytes)
        }
        is NearbyFrame.Ack -> { out.writeByte(3); id(frame.id) }
        is NearbyFrame.RelayMode -> { out.writeByte(4); out.writeBoolean(frame.enabled) }
        is NearbyFrame.RelayParcelOffer -> {
            val bytes = frame.envelope.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..nearbyRelayEnvelopeLimit)
            out.writeByte(5); id(frame.token); out.writeShort(bytes.size); out.write(bytes)
        }
        is NearbyFrame.RelayAnswer -> { out.writeByte(6); id(frame.token); out.writeBoolean(frame.accepted) }
    }
    out.flush()
}

internal fun readNearbyFrame(input: DataInputStream, relayNegotiated: Boolean = false): NearbyFrame {
    fun requireRelay() { if (!relayNegotiated) throw IOException("Nearby relay was not negotiated") }
    fun flag(): Boolean = when (input.readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> throw IOException("Invalid nearby relay flag")
    }
    fun id() = UUID(input.readLong(), input.readLong())
    return when (input.readUnsignedByte()) {
        1 -> NearbyFrame.Ready
        2 -> {
            val identifier = id()
            val count = input.readUnsignedShort()
            if (count !in 1..nearbyTextLimit) throw IOException("Invalid nearby message size")
            val bytes = ByteArray(count).also { input.readFully(it) }
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            if (text.isBlank()) throw IOException("Empty nearby message")
            NearbyFrame.Text(identifier, text)
        }
        3 -> NearbyFrame.Ack(id())
        4 -> { requireRelay(); NearbyFrame.RelayMode(flag()) }
        5 -> {
            requireRelay()
            val token = id()
            val length = input.readUnsignedShort()
            if (length !in 1..nearbyRelayEnvelopeLimit) throw IOException("Invalid nearby parcel size")
            val bytes = ByteArray(length).also { input.readFully(it) }
            NearbyFrame.RelayParcelOffer(token, Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
        }
        6 -> { requireRelay(); NearbyFrame.RelayAnswer(id(), flag()) }
        else -> throw IOException("Unrecognized nearby frame")
    }
}

internal data class NearbyMessage(val id: UUID, val text: String, val outgoing: Boolean, val received: Boolean)

/** Owned by the foreground screen. All changes happen serially on the UI dispatcher. */
internal class NearbyConversation {
    private val entries = linkedMapOf<UUID, NearbyMessage>()
    private val sent = mutableSetOf<UUID>()
    var pinned: String? = null
        private set
    var peer: String? = null
        private set
    private var peerReady = false
    val ready get() = peer != null && peer == pinned && peerReady
    fun messages(): List<NearbyMessage> = entries.values.toList()

    fun connected(fingerprint: String): List<NearbyFrame> {
        disconnected()
        require(pinned == null || pinned == fingerprint) { "Different nearby phone" }
        peer = fingerprint
        return if (pinned == fingerprint) listOf(NearbyFrame.Ready) else emptyList()
    }

    fun disconnected() { peer = null; peerReady = false; sent.clear() }

    fun approve(displayed: String): List<NearbyFrame> {
        require(peer != null && peer == displayed && (pinned == null || pinned == displayed))
        pinned = displayed
        return listOf(NearbyFrame.Ready) + pending()
    }

    fun queue(text: String): List<NearbyFrame> {
        require(pinned != null && text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size in 1..nearbyTextLimit)
        require(entries.values.count { it.outgoing } < messageLimit) { "Send limit reached" }
        val id = UUID.randomUUID()
        entries[id] = NearbyMessage(id, text, outgoing = true, received = false)
        return pending()
    }

    fun receive(frame: NearbyFrame): List<NearbyFrame> {
        check(peer != null)
        if (frame == NearbyFrame.Ready) {
            peerReady = true
            return pending()
        }
        check(ready) { "Both people must verify the connection first" }
        return when (frame) {
            is NearbyFrame.Text -> {
                val old = entries[frame.id]
                if (old == null) {
                    require(entries.values.count { !it.outgoing } < messageLimit)
                    entries[frame.id] = NearbyMessage(frame.id, frame.text, outgoing = false, received = true)
                } else require(!old.outgoing && old.text == frame.text)
                listOf(NearbyFrame.Ack(frame.id))
            }
            is NearbyFrame.Ack -> {
                val item = entries[frame.id]
                require(item != null && item.outgoing && (item.received || frame.id in sent))
                entries[frame.id] = item.copy(received = true)
                emptyList()
            }
            is NearbyFrame.Relay -> error("Relay frame requires an authenticated parcel session")
            NearbyFrame.Ready -> error("Handled above")
        }
    }

    private fun pending(): List<NearbyFrame> = if (!ready) emptyList() else entries.values
        .filter { it.outgoing && !it.received && sent.add(it.id) }
        .map { NearbyFrame.Text(it.id, it.text) }

    fun clear() { disconnected(); pinned = null; entries.clear() }
}

internal class NearbyRelayOffer(val token: UUID, val peer: String, val envelope: String) {
    override fun toString() = "NearbyRelayOffer(redacted)"
}

internal data class NearbyRelayReceipt(val token: UUID, val accepted: Boolean)

/** One foreground session. A relay acceptance is an acknowledgement from this hop alone. */
internal class NearbyRelayWire {
    var enabled = false
        private set
    private var peer: String? = null
    private var announced = false
    private var peerEnabled = false
    private var attempts = 0
    private val seen = mutableSetOf<UUID>()
    var offer: NearbyRelayOffer? = null
        private set
    var sending: UUID? = null
        private set
    var receipt: NearbyRelayReceipt? = null
        private set
    val capable get() = peer != null
    val ready get() = capable && enabled && peerEnabled

    fun verified(fingerprint: String?, negotiated: Boolean): List<NearbyFrame> {
        if (!negotiated || fingerprint == null) return emptyList()
        check(peer == null || peer == fingerprint)
        peer = fingerprint
        return announce()
    }

    fun enable(value: Boolean): List<NearbyFrame> {
        if (enabled == value) return emptyList()
        enabled = value
        if (!value) clearOffers()
        return announce()
    }

    private fun announce(): List<NearbyFrame> {
        if (!capable || announced == enabled) return emptyList()
        announced = enabled
        return listOf(NearbyFrame.RelayMode(enabled))
    }

    fun send(encoded: String): NearbyFrame.RelayParcelOffer? {
        if (!ready || sending != null || attempts >= 32 || encoded.length !in 1..nearbyRelayEnvelopeLimit ||
            encoded.toByteArray(Charsets.UTF_8).size > nearbyRelayEnvelopeLimit) return null
        val token = UUID.randomUUID()
        attempts++
        sending = token
        receipt = null
        return NearbyFrame.RelayParcelOffer(token, encoded)
    }

    fun receive(frame: NearbyFrame.Relay): List<NearbyFrame> {
        val fingerprint = checkNotNull(peer) { "Relay requires a verified TLS peer" }
        when (frame) {
            is NearbyFrame.RelayMode -> {
                peerEnabled = frame.enabled
                if (!peerEnabled) clearOffers()
            }
            is NearbyFrame.RelayParcelOffer -> {
                // Never retain an envelope before both people opt in. The peer may have raced a switch-off.
                if (!ready) return emptyList()
                check(seen.size < 32 && frame.token !in seen) { "Repeated or excessive nearby parcel offers" }
                seen.add(frame.token)
                if (attempts >= 32) return listOf(NearbyFrame.RelayAnswer(frame.token, false))
                attempts++
                if (offer != null) return listOf(NearbyFrame.RelayAnswer(frame.token, false))
                offer = NearbyRelayOffer(frame.token, fingerprint, frame.envelope)
            }
            is NearbyFrame.RelayAnswer -> {
                // An answer can race local cancellation. It cannot acknowledge another transaction.
                if (ready && sending == frame.token) {
                    sending = null
                    receipt = NearbyRelayReceipt(frame.token, frame.accepted)
                }
            }
        }
        return emptyList()
    }

    fun current(value: NearbyRelayOffer) = ready && offer === value && peer == value.peer

    fun answer(value: NearbyRelayOffer, accepted: Boolean): NearbyFrame.RelayAnswer? {
        if (!current(value)) return null
        offer = null
        return NearbyFrame.RelayAnswer(value.token, accepted)
    }

    private fun clearOffers() { offer = null; sending = null; receipt = null }

    fun disconnected() {
        peer = null
        announced = false
        peerEnabled = false
        clearOffers()
    }

    fun clear() { disconnected(); enabled = false; attempts = 0; seen.clear() }
}
