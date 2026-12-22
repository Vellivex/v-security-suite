package com.vellivex.messenger

internal data class ChatSharing(val read: Boolean = false, val typing: Boolean = false, val delivery: Boolean = false,
    val attachmentDelivery: Boolean = false, val groupDelivery: Boolean = false, val groupAttachmentDelivery: Boolean = false) {
    val sharesGroupDelivery get() = groupDelivery || groupAttachmentDelivery
}

internal class ChatVisit(val account: String, val roomId: String) {
    @Volatile var visible = true
    var lastRead: String? = null
    var refreshReceiptsAt = 0L
    var receiptPositions: Map<String, Set<String>> = emptyMap()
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

internal fun readableRow(offset: Int, height: Int, viewportStart: Int, viewportEnd: Int): Boolean {
    if (height <= 0 || viewportStart >= viewportEnd) return false
    val pixels = minOf(offset.toLong() + height, viewportEnd.toLong()) - maxOf(offset, viewportStart)
    return pixels * 2 >= minOf(height.toLong(), viewportEnd.toLong() - viewportStart)
}
