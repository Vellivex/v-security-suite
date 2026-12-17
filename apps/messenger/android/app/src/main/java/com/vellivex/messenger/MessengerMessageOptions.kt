package com.vellivex.messenger

import org.json.JSONObject

// Keep pins inside the room's encrypted message stream instead of a clear-text state event.
internal const val MESSAGE_PIN_FIELD = "com.vellivex.message_pin.v1"
private const val MESSAGE_PIN_FALLBACK = "Updated pinned messages"

internal val pinDurations = linkedMapOf(86_400_000L to "24 hours", 604_800_000L to "7 days",
    2_592_000_000L to "30 days", 0L to "Until unpinned")

internal data class MessagePin(val target: String, val active: Boolean, val duration: Long = 0L) {
    init { require(duration in pinDurations && (active || duration == 0L)) }
    fun content() = JSONObject().put("msgtype", "m.text").put("body", MESSAGE_PIN_FALLBACK)
        .put(MESSAGE_PIN_FIELD, JSONObject().put("target", target).put("active", active).put("duration", duration))
}

internal fun readPin(content: JSONObject): MessagePin? {
    if (content.opt("msgtype") != "m.text" || content.opt("body") != MESSAGE_PIN_FALLBACK ||
        content.has("m.relates_to") || content.has("m.new_content") || content.has(POLL_FIELD) ||
        content.has(EXPIRY_FIELD) || content.has(FORWARDED_FIELD) || content.has(VIEW_ONCE_FIELD)) return null
    val pin = content.optJSONObject(MESSAGE_PIN_FIELD) ?: return null
    if (pin.length() != 3) return null
    val target = pin.opt("target") as? String ?: return null
    if (!validPollEventId(target)) return null
    val duration = pin.opt("duration") as? Number ?: return null
    val active = pin.opt("active") as? Boolean ?: return null
    if ((duration !is Int && duration !is Long) || duration.toLong() !in pinDurations ||
        (!active && duration.toLong() != 0L)) return null
    return MessagePin(target, active, duration.toLong())
}

internal fun MessengerMessage.canPinMessage() = validPollEventId(id) && !callRecord &&
    expiresAt == null && groupRequest == null && attachment?.viewOnce != true &&
    location == null && messengerTransferName(text) == null &&
    delivery in setOf(MessengerDelivery.Sent, MessengerDelivery.Received)

internal class MessagePins {
    private val active = linkedMapOf<String, Long>()
    fun apply(update: MessagePin, sentAt: Long = 0L) {
        if (sentAt < 0 || sentAt > Long.MAX_VALUE - update.duration) return
        expire(sentAt)
        active.remove(update.target)
        if (update.active) {
            active[update.target] = if (update.duration == 0L) Long.MAX_VALUE else sentAt + update.duration
            if (active.size > 3) active.remove(active.keys.first())
        }
    }
    fun expire(now: Long) { active.entries.removeAll { it.value <= now } }
    fun contains(id: String) = id in active
    fun rank(id: String) = active.keys.indexOf(id)
    fun nextExpiry(): Long? = active.values.minOrNull()?.takeIf { it < Long.MAX_VALUE }
}

// Bound payloads, support compound emoji, and reject arbitrary text and direction controls.
internal fun validChatReaction(value: String): Boolean {
    if (value.isEmpty() || value.length > 48) return false
    val points = value.codePoints().toArray()
    if (points[0] in 0x1F1E6..0x1F1FF) return points.size == 2 && points[1] in 0x1F1E6..0x1F1FF
    if (points[0] in 48..57 || points[0] == 35 || points[0] == 42)
        return (points.size == 2 || (points.size == 3 && points[1] == 0xFE0F)) && points.last() == 0x20E3
    if (points[0] == 0x1F3F4 && points.size in 4..10 && points.last() == 0xE007F)
        return (1 until points.lastIndex).all { points[it] in 0xE0061..0xE007A || points[it] in 0xE0030..0xE0039 }
    var index = 0
    while (index < points.size) {
        val base = points[index++]
        if (base in 0x1F3FB..0x1F3FF || base in 0x1F1E6..0x1F1FF) return false
        if (base !in 0x1F000..0x1FAFF && base !in 0x2600..0x27BF && base !in 0x2300..0x23FF &&
            base !in 0x2190..0x21FF && base !in 0x2B00..0x2BFF && base !in otherChatSymbols) return false
        if (points.getOrNull(index) == 0xFE0F) index++
        if (index < points.size && points[index] in 0x1F3FB..0x1F3FF) index++
        if (index == points.size) return true
        if (points[index++] != 0x200D || index == points.size) return false
    }
    return false
}

private val otherChatSymbols = setOf(0xA9, 0xAE, 0x203C, 0x2049, 0x2122, 0x2139, 0x24C2, 0x25AA, 0x25AB,
    0x25B6, 0x25C0, 0x25FB, 0x25FC, 0x25FD, 0x25FE, 0x2934, 0x2935, 0x3030, 0x303D, 0x3297, 0x3299)
