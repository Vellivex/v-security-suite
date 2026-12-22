package com.vellivex.messenger

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Limits the plaintext held by this viewer to a single short direct text and a maximum of five minutes.
internal val OPEN_TEXT_WINDOWS = listOf(5_000L, 30_000L, 60_000L, 300_000L)

internal val MessengerMessage.bodyCovered: Boolean get() = openWindowMillis != 0L || waitingForRead

internal fun MessengerMessage.withoutPrivateBody() = if (!bodyCovered) this else
    MessengerMessage(id, sender, "", timestampMillis, own, delivery, expiresAt = expiresAt,
        openWindowMillis = openWindowMillis, waitingForRead = waitingForRead)

internal fun MessengerRoom.allowsPrivateOpening(owner: String, peer: String, key: ContactKeyRevision?): Boolean =
    membership == MessengerMembership.Joined && encrypted && !isGroup && !selfNotes && members.isEmpty() &&
        owner.isNotBlank() && peer.isNotBlank() && peer != owner && peerId == peer &&
        peerVerified && !contactKeyChanged && !contactComparison.requiresCheck &&
        key != null && key == contactKeyRevision

/** A single local display. Its encrypted hide marker is already durable, including for earlier app versions.
 * A closing screen, an elapsed deadline or either clock going backwards ends the view permanently. */
internal class OpenedLocalText private constructor(
    private val owner: String, private val room: String, private val peer: String, private val key: ContactKeyRevision,
    private val started: Long, private val tick: Long, val duration: Long, value: String,
) {
    @Volatile private var body: String? = value
    private val finished = MutableStateFlow(false)
    private var previous = duration
    val closed = finished.asStateFlow()
    override fun toString() = "OpenedLocalText(private)"

    fun permitted(state: MessengerState): Boolean = state.userId == owner && state.selectedRoomId == room &&
        state.recovery == MessengerRecovery.Ready && state.verification == null &&
        state.connection == MessengerConnection.Synced && state.selectedRoom?.allowsPrivateOpening(owner, peer, key) == true

    fun close() {
        body = null
        finished.value = true
    }

    @Synchronized fun remaining(now: Long, elapsed: Long): Long {
        if (body == null) return 0L
        if (now < started || elapsed < tick) {
            close()
            return 0L
        }
        previous = minOf(previous, duration - maxOf(now - started, elapsed - tick))
        if (previous <= 0L) close()
        return previous.coerceAtLeast(0L)
    }

    fun read(now: Long, elapsed: Long): String? = if (remaining(now, elapsed) > 0L) body else null

    companion object {
        // No body may leave the repository until the existing local hide operation has succeeded.
        fun consume(owner: String, room: MessengerRoom, message: MessengerMessage, now: Long, elapsed: Long,
            persistHide: () -> Unit): OpenedLocalText? {
            val deadline = message.expiresAt ?: return null
            val key = room.contactKeyRevision ?: return null
            if (!room.allowsPrivateOpening(owner, message.sender, key) || now <= 0L || elapsed < 0L ||
                !validPollEventId(message.id) || message.openWindowMillis !in OPEN_TEXT_WINDOWS ||
                message.own || message.delivery != MessengerDelivery.Received || message.attachment != null ||
                message.location != null || message.poll != null || message.groupRequest != null ||
                message.callRecord || message.callInvite != null || message.groupCallEvent != null ||
                message.text.isBlank() || message.text.encodeToByteArray().size > 4096 ||
                messengerTransferName(message.text) != null || deadline <= now) return null
            val window = minOf(message.openWindowMillis, deadline - now)
            persistHide()
            return OpenedLocalText(owner, room.id, message.sender, key, now, elapsed, window, message.text)
        }
    }
}
