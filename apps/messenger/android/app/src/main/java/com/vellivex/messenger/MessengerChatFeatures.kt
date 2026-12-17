package com.vellivex.messenger

import org.json.JSONObject

internal data class ChatExpiry(val label: String, val millis: Long) {
    init { require(millis in 1_000L..2_419_200_000L && millis % 1_000L == 0L) }

    companion object {
        val Hour = ChatExpiry("1 hour", 3_600_000)
        val Day = ChatExpiry("24 hours", 86_400_000)
        val Week = ChatExpiry("7 days", 604_800_000)
        val entries = listOf(Hour, Day, Week, ChatExpiry("30 seconds", 30_000),
            ChatExpiry("5 minutes", 300_000), ChatExpiry("8 hours", 28_800_000),
            ChatExpiry("4 weeks", 2_419_200_000))

        fun fromMillis(value: Long): ChatExpiry? {
            if (value !in 1_000L..2_419_200_000L || value % 1_000L != 0L) return null
            entries.firstOrNull { it.millis == value }?.let { return it }
            val (unit, name) = listOf(86_400_000L to "day", 3_600_000L to "hour", 60_000L to "minute", 1_000L to "second")
                .first { value % it.first == 0L }
            val amount = value / unit
            return ChatExpiry("$amount $name" + if (amount == 1L) "" else "s", value)
        }
    }
}

// A choice holding null means explicitly Off. A missing choice inherits the conversation default.
internal data class ChatTimerChoice(val duration: ChatExpiry?)

internal const val EXPIRY_FIELD = "com.vellivex.timed_text"
internal const val FORWARDED_FIELD = "com.vellivex.forwarded"
internal const val TIMED_FALLBACK = "Disappearing message · open in an updated Vellivex Messenger"

internal data class TimedText(val text: String, val expiresAt: Long)

internal fun parseTimedText(content: JSONObject, sentAt: Long): TimedText? {
    val timed = content.optJSONObject(EXPIRY_FIELD) ?: return null
    if (content.optString("msgtype") != "m.text" || content.optString("body") != TIMED_FALLBACK ||
        sentAt < 0 || timed.opt("version") != 1) return null
    val duration = timed.opt("duration_ms") as? Number ?: return null
    if (duration !is Long && duration !is Int) return null
    val expiry = ChatExpiry.fromMillis(duration.toLong()) ?: return null
    if (sentAt > Long.MAX_VALUE - expiry.millis) return null
    val text = timed.opt("text") as? String ?: return null
    if (text.isBlank() || text.encodeToByteArray().size > 4096) return null
    return TimedText(text, sentAt + expiry.millis)
}

internal fun timedTextContent(text: String, expiry: ChatExpiry) = JSONObject().put("msgtype", "m.text")
    .put("body", TIMED_FALLBACK).put(EXPIRY_FIELD, JSONObject().put("version", 1)
        .put("text", text).put("duration_ms", expiry.millis))

internal fun MessengerState.withoutExpiredTexts(now: Long = System.currentTimeMillis()): MessengerState {
    if (messages.none { it.expiresAt != null && it.expiresAt <= now }) return this
    return copy(messages = messages.filter { it.expiresAt == null || it.expiresAt > now })
}

internal fun MessengerMessage.canForward() = groupRequest == null && location == null && poll == null && attachment?.viewOnce != true && expiresAt == null && !callRecord &&
    delivery in setOf(MessengerDelivery.Received, MessengerDelivery.Sent) && messengerTransferName(text) == null

internal fun MessengerMessage.canEdit() = own && attachment == null && canForward()

internal fun MessengerRoom.isForwardDestination(currentRoomId: String?) = id != currentRoomId && encrypted && canPost &&
    peerVerified && membership == MessengerMembership.Joined

internal fun searchChatMessages(messages: List<MessengerMessage>, query: String): List<MessengerMessage> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return messages.asReversed().filter {
        if (it.expiresAt != null || it.attachment?.viewOnce == true) return@filter false
        (it.attachment?.name?.contains(needle, ignoreCase = true) == true) ||
            (messengerTransferName(it.text) == null && it.text.contains(needle, ignoreCase = true)) ||
            it.sender.contains(needle, ignoreCase = true)
    }
}
