package com.vellivex.messenger

internal data class ChatSharing(val read: Boolean = false, val typing: Boolean = false, val delivery: Boolean = false,
    val attachmentDelivery: Boolean = false, val groupDelivery: Boolean = false, val groupAttachmentDelivery: Boolean = false) {
    val sharesGroupDelivery get() = groupDelivery || groupAttachmentDelivery
}

internal class ChatVisit(val account: String, val roomId: String) {
    @Volatile var visible = true
    var lastRead: String? = null
        private set
    private var lastReadAt = 0L
    private var renewTypingAt = 0L
    var refreshReceiptsAt = 0L
    var receiptPositions: Map<String, Set<String>> = emptyMap()

    // Keep an active indicator alive without sending the composition cadence.
    fun typingDue(now: Long) = visible && now >= renewTypingAt
    fun typingSent(now: Long) { renewTypingAt = now + 8_000L }
    fun typingStopped() { renewTypingAt = 0L }

    // Trust timeline order over equal or skewed clocks. If an older page has
    // fallen out of the loaded window, require a newer server timestamp.
    fun canAdvance(messages: List<MessengerMessage>, id: String, recorded: Set<String> = emptySet()): Boolean {
        if (!visible || lastRead == id || id in recorded || visibleReadTarget(messages, setOf(id)) != id) return false
        val target = messages.indexOfLast { it.id == id }
        if (recorded.isNotEmpty() && messages.indexOfLast { it.id in recorded } >= target) return false
        val prior = lastRead ?: return true
        val previous = messages.indexOfLast { it.id == prior }
        return if (previous >= 0) target > previous else messages[target].timestampMillis > lastReadAt
    }

    fun readSent(message: MessengerMessage) {
        lastRead = message.id
        lastReadAt = message.timestampMillis
    }
}

// Keep a single cursor per verified account for this foreground visit only. Expand
// names on request instead of attaching a copy of the roster to every message.
internal data class ChatActivityStatus(val typing: Int = 0, private val outgoing: Map<String, Int> = emptyMap(),
    private val through: Map<String, Int> = emptyMap()) {
    val readCounts = buildMap {
        for ((id, index) in outgoing) {
            val count = through.values.count { it >= index }
            if (count > 0) put(id, count)
        }
    }
    fun readers(id: String): Set<String> {
        val index = outgoing[id] ?: return emptySet()
        return through.filterValues { it >= index }.keys
    }
}

// Receipt positions come from explicit public Matrix receipts. A peer's own message is not proof of reading.
internal fun chatReadStatus(typing: Int, messages: List<MessengerMessage>, positions: Map<String, Set<String>>,
    peers: Set<String>): ChatActivityStatus {
    if (positions.isEmpty() || peers.isEmpty()) return ChatActivityStatus(typing)
    val indices = messages.mapIndexed { index, message -> message.id to index }.toMap()
    val ends = peers.mapNotNull { peer ->
        positions[peer]?.mapNotNull(indices::get)?.maxOrNull()?.let { peer to it }
    }.toMap()
    if (ends.isEmpty()) return ChatActivityStatus(typing)
    val outgoing = messages.mapIndexedNotNull { index, message ->
        if (message.own && message.delivery == MessengerDelivery.Sent && message.id.startsWith('$'))
            message.id to index else null
    }.toMap()
    return ChatActivityStatus(typing, outgoing, ends)
}

internal fun readCounts(messages: List<MessengerMessage>, positions: List<Set<String>>): Map<String, Int> {
    val peers = positions.mapIndexed { index, ids -> index.toString() to ids }.toMap()
    return chatReadStatus(0, messages, peers, peers.keys).readCounts
}

internal fun MessengerRoom.activityPeers(account: String): Set<String> {
    if (!encrypted || !peerVerified || membership != MessengerMembership.Joined) return emptySet()
    return if (isGroup && canReadHistory)
        members.filter { it.verified && it.membership == MessengerMembership.Joined && it.userId != account }
            .mapTo(mutableSetOf()) { it.userId }
    else if (!isGroup) setOfNotNull(peerId?.takeIf { it != account })
    else emptySet()
}

internal fun visibleReadTarget(messages: List<MessengerMessage>, visibleIds: Set<String>): String? =
    messages.lastOrNull { !it.own && it.delivery == MessengerDelivery.Received && !it.bodyCovered &&
        it.id.startsWith('$') && it.id in visibleIds }?.id

// Select every covered text in this viewport. The public receipt cursor deliberately
// selects just one message and cannot represent skipped or separately loaded pages.
internal fun visibleTimedTexts(messages: List<MessengerMessage>, visibleIds: Set<String>): List<MessengerMessage> =
    messages.filter { it.waitingForRead && !it.own && it.delivery == MessengerDelivery.Received &&
        it.openWindowMillis == 0L && it.text.isEmpty() && validPollEventId(it.id) && it.id in visibleIds }

// A public read receipt also requires the end of the message to be visible.
internal fun readableReceiptRow(offset: Int, height: Int, viewportStart: Int, viewportEnd: Int) =
    offset.toLong() + height <= viewportEnd && readableRow(offset, height, viewportStart, viewportEnd)

internal fun readableRow(offset: Int, height: Int, viewportStart: Int, viewportEnd: Int): Boolean {
    if (height <= 0 || viewportStart >= viewportEnd) return false
    val pixels = minOf(offset.toLong() + height, viewportEnd.toLong()) - maxOf(offset, viewportStart)
    return pixels * 2 >= minOf(height.toLong(), viewportEnd.toLong() - viewportStart)
}
