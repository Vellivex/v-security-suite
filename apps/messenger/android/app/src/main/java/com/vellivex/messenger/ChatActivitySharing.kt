package com.vellivex.messenger

internal data class ChatSharing(val read: Boolean = false, val typing: Boolean = false, val delivery: Boolean = false,
    val attachmentDelivery: Boolean = false)

internal class ChatVisit(val account: String, val roomId: String) {
    @Volatile var visible = true
    var lastRead: String? = null
    var refreshReceiptsAt = 0L
    var receiptPositions: List<Set<String>> = emptyList()
}

internal data class ChatActivityStatus(val typing: Int = 0, val readCounts: Map<String, Int> = emptyMap())

// Receipt positions come from explicit public Matrix receipts. A peer's own message is not proof of reading.
internal fun readCounts(messages: List<MessengerMessage>, positions: List<Set<String>>): Map<String, Int> {
    val indices = messages.mapIndexed { index, message -> message.id to index }.toMap()
    val ends = positions.mapNotNull { candidates -> candidates.mapNotNull(indices::get).maxOrNull() }
    return buildMap {
        messages.forEachIndexed { index, message ->
            if (message.own && message.delivery == MessengerDelivery.Sent) {
                val count = ends.count { it >= index }
                if (count > 0) put(message.id, count)
            }
        }
    }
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
    messages.lastOrNull { !it.own && it.delivery == MessengerDelivery.Received &&
        it.id.startsWith('$') && it.id in visibleIds }?.id
