package com.vellivex.messenger

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun mediaDeadlineOpen(expiresAt: Long?, now: Long): Boolean =
    expiresAt == null || now >= 0L && now < expiresAt

internal fun MessengerRoom?.allowsMediaRead(): Boolean =
    this != null && encrypted && membership == MessengerMembership.Joined &&
        (if (isGroup) canReadHistory else peerVerified && !contactKeyChanged && !contactComparison.requiresCheck)

// Pin the original event, deadline and verified audience while bytes are in flight
// or on screen. Reactions and a consumed view-once marker may change independently.
internal class AttachmentReadTarget(private val owner: String, room: MessengerRoom, message: MessengerMessage) {
    private val roomId = room.id
    private val peer = room.peerId
    private val revision = room.contactKeyRevision
    private val group = room.isGroup
    private val members = room.members
    private val notes = room.selfNotes
    private val sender = message.sender
    private val sentAt = message.timestampMillis
    private val own = message.own
    val id = message.id
    val attachment = requireNotNull(message.attachment)
    val expiresAt = message.expiresAt

    fun matches(room: MessengerRoom?, row: MessengerMessage?, now: Long = System.currentTimeMillis()): Boolean =
        room != null && room.id == roomId && room.allowsMediaRead() && room.peerId == peer &&
            room.contactKeyRevision == revision && room.isGroup == group && room.members == members &&
            room.selfNotes == notes && row != null && row.id == id && row.sender == sender &&
            row.timestampMillis == sentAt && row.own == own && row.attachment == attachment &&
            row.expiresAt == expiresAt && mediaDeadlineOpen(expiresAt, now)

    fun current(state: MessengerState, now: Long = System.currentTimeMillis()): Boolean =
        state.userId == owner && state.recovery == MessengerRecovery.Ready &&
            matches(state.selectedRoom, state.messages.singleOrNull { it.id == id }, now)
}

// Keep ownership outside the IO dispatcher. A cancelled withContext can discard an
// otherwise successful return while resuming the UI, so the inner finally alone
// cannot reliably clear a downloaded buffer.
internal suspend fun receiveAttachmentBytes(now: () -> Long = System::currentTimeMillis,
    transfer: suspend (hold: (ByteArray, Long?) -> Unit) -> Boolean): ByteArray? {
    var pending: ByteArray? = null
    var deadline: Long? = null
    try {
        val allowed = transfer { bytes, expiresAt ->
            check(pending == null)
            pending = bytes
            deadline = expiresAt
        }
        currentCoroutineContext().ensureActive()
        if (!allowed || !mediaDeadlineOpen(deadline, now())) return null
        return pending.also { pending = null }
    } finally {
        pending?.fill(0)
    }
}

// An open preview can survive a manual clock correction. Never extend its original
// window. Close immediately on a backwards jump or when either clock reaches the end.
internal class MediaPreviewWindow(private val deadline: Long, wall: Long, elapsed: Long) {
    private var lastWall = wall
    private var lastElapsed = elapsed
    private var left = if (wall >= 0L && elapsed >= 0L && deadline > wall) deadline - wall else 0L

    fun remaining(wall: Long, elapsed: Long): Long {
        left = if (left <= 0L || wall < lastWall || elapsed < lastElapsed || wall >= deadline) 0L
            else minOf(deadline - wall, left - (elapsed - lastElapsed)).coerceAtLeast(0L)
        lastWall = wall
        lastElapsed = elapsed
        return left
    }
}
