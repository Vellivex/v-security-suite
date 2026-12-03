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
}

internal const val nearbyTextLimit = 4096
private const val messageLimit = 100

internal fun writeNearbyFrame(out: DataOutputStream, frame: NearbyFrame) {
    fun id(value: UUID) { out.writeLong(value.mostSignificantBits); out.writeLong(value.leastSignificantBits) }
    when (frame) {
        NearbyFrame.Ready -> out.writeByte(1)
        is NearbyFrame.Text -> {
            val bytes = frame.text.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..nearbyTextLimit)
            out.writeByte(2); id(frame.id); out.writeShort(bytes.size); out.write(bytes)
        }
        is NearbyFrame.Ack -> { out.writeByte(3); id(frame.id) }
    }
    out.flush()
}

internal fun readNearbyFrame(input: DataInputStream): NearbyFrame {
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
            NearbyFrame.Ready -> error("Handled above")
        }
    }

    private fun pending(): List<NearbyFrame> = if (!ready) emptyList() else entries.values
        .filter { it.outgoing && !it.received && sent.add(it.id) }
        .map { NearbyFrame.Text(it.id, it.text) }

    fun clear() { disconnected(); pinned = null; entries.clear() }
}
