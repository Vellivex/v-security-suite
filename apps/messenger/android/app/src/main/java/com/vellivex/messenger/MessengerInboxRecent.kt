package com.vellivex.messenger

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

// Reading a chat list must never join, verify or send a read receipt. Asking
// the SDK for a snippet requires the same audience as a trusted conversation.
internal fun MessengerRoom.inboxReadable(account: String, verifying: String? = null): Boolean {
    if (sharedTimerUnavailable || account.isBlank() || id.isBlank() || verifying == account || membership != MessengerMembership.Joined ||
        !encrypted || !peerVerified || contactKeyChanged || contactComparison.requiresCheck) return false
    if (selfNotes) return !isGroup && peerId == null && canReadHistory && members.isEmpty()
    if (!isGroup) return !peerId.isNullOrBlank() && peerId != account && peerId != verifying && contactKeyRevision != null
    return canReadHistory && peerId == null && members.size in 2..GROUP_MAX_MEMBERS &&
        members.all { it.verified && it.userId.isNotBlank() && it.userId != verifying } &&
        members.map { it.userId }.toSet().size == members.size &&
        members.any { it.userId == account && it.membership == MessengerMembership.Joined } &&
        members.any { it.userId != account && it.membership == MessengerMembership.Joined }
}

private fun inboxLine(value: String, limit: Int): String = buildString {
    for (c in value) {
        if (length >= limit) break
        when {
            c.isWhitespace() || c.isISOControl() -> if (isNotEmpty() && last() != ' ') append(' ')
            Character.getType(c) != Character.FORMAT.toInt() || c == '\u200d' -> append(c)
        }
    }
    if (isNotEmpty() && last().isHighSurrogate()) setLength(length - 1)
}.trim()

private fun MessengerMessage.inboxBody(): String = when {
    expiresAt != null -> "Disappearing message"
    attachment?.viewOnce == true -> "View-once media"
    attachment != null -> when (attachment.kind) {
        MessengerAttachmentKind.Image -> "Photo"
        MessengerAttachmentKind.Gif -> "GIF"
        MessengerAttachmentKind.Video -> "Video"
        MessengerAttachmentKind.Voice -> "Voice note"
        MessengerAttachmentKind.Audio -> "Audio"
        MessengerAttachmentKind.File -> "File"
    }
    location != null -> "Shared location"
    groupRequest != null -> "Group request"
    groupCallEvent != null -> "Group call"
    callInvite != null || callRecord -> "Call"
    poll != null -> "Poll"
    messengerTransferName(text) != null -> "Private package"
    text.contains("||") -> "Spoiler"
    else -> inboxLine(parseChatDisplay(text).text, 120).ifEmpty { "Message" }
}

// A preview can outlive a rule change or the first read in an open group.
// Recheck its local limit before reusing even its author and timestamp.
private fun IncomingTimers.previewLimit(room: String, event: String, time: Long, media: Boolean, now: Long) =
    if (media) mediaDeadline(room, time) else deadline(room, time, event, now)

// In-memory only. Discard full messages, attachments and locations before
// composition. With previews off, keep only ordering and revalidation fields.
internal class InboxRecent private constructor(
    private val account: String, private val source: MessengerRoom, private val sender: String,
    private val event: String, val time: Long, val expiresAt: Long?, val author: String?, val line: String?,
    private val media: Boolean, private val localLimit: Long?, private val sharedLimit: Long?,
) {
    override fun toString() = "InboxRecent(private)"

    fun current(owner: String, room: MessengerRoom, policy: MessengerSafetyPolicy,
        verifying: String?, now: Long): Boolean =
        owner == account && room.id == source.id && room.inboxReadable(owner, verifying) &&
            room.isGroup == source.isGroup && room.selfNotes == source.selfNotes &&
            room.peerId == source.peerId && room.contactKeyRevision == source.contactKeyRevision &&
            room.contactComparison == source.contactComparison && room.members == source.members &&
            policy.visibleRoom(room)?.inboxReadable(owner, verifying) == true &&
            policy.allows(room.id, sender, event, time) && (expiresAt == null || now < expiresAt) &&
            sharedLimit == policy.sharedDeadline(room.id, time) &&
            (sender == owner || localLimit == policy.incomingTimers.previewLimit(room.id, event, time, media, now))

    companion object {
        fun from(owner: String, room: MessengerRoom, row: MessengerMessage, policy: MessengerSafetyPolicy,
            showText: Boolean, now: Long = System.currentTimeMillis()): InboxRecent? {
            if (!room.inboxReadable(owner) || !validPollEventId(row.id) ||
                row.timestampMillis <= 0L || row.timestampMillis > now + 30_000L ||
                row.own != (row.sender == owner) ||
                row.delivery != (if (row.own) MessengerDelivery.Sent else MessengerDelivery.Received)) return null
            val member = if (room.isGroup) room.members.singleOrNull {
                it.userId == row.sender && it.membership == MessengerMembership.Joined && it.verified
            } ?: return null else null
            if (!room.isGroup && !row.own && row.sender != room.peerId) return null
            val message = policy.messageDeadline(room, row, now).withoutPrivateBody()
            val author = when {
                !showText || message.expiresAt != null || message.attachment?.viewOnce == true -> null
                message.own && !room.selfNotes -> "You"
                else -> member?.label?.let { inboxLine(it, 24) }?.takeIf { it.isNotEmpty() }
            }
            val media = row.attachment != null
            val local = if (row.own) null else policy.incomingTimers.previewLimit(room.id, row.id, row.timestampMillis, media, now)
            return InboxRecent(owner, room, message.sender, message.id, message.timestampMillis,
                message.expiresAt, author, if (showText) message.inboxBody() else null, media, local,
                policy.sharedDeadline(room.id, row.timestampMillis))
                .takeIf { it.current(owner, room, policy, null, now) }
        }
    }
}

internal fun orderInboxRooms(rooms: List<MessengerRoom>, recent: Map<String, InboxRecent>): List<MessengerRoom> =
    rooms.sortedWith(compareByDescending<MessengerRoom> { it.pinned }
        .thenByDescending { it.membership == MessengerMembership.Invited }
        .thenByDescending { recent[it.id]?.time ?: 0L })

internal fun inboxTimeLabel(time: Long, now: Long, zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()): String {
    val date = Instant.ofEpochMilli(time).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val pattern = when (date.toLocalDate()) {
        today -> return date.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))
        today.minusDays(1) -> return "Yesterday"
        in today.minusDays(6)..today -> "EEE"
        else -> if (date.year == today.year) "d MMM" else "MMM yy"
    }
    return date.format(DateTimeFormatter.ofPattern(pattern, locale))
}
