package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

internal const val DEVICE_DELIVERY_FIELD = "com.vellivex.delivery.v1"
private const val DEVICE_DELIVERY_BODY = "Device delivery confirmation"
private const val DELIVERY_BATCH = 16
private const val DELIVERY_QUEUE = 64
private const val DELIVERY_AGE = 10L * 60 * 1000

private fun isDeliveredEventId(id: String): Boolean = id.length in 2..255 && id.startsWith('$') &&
    id.all { it.code in 33..126 }

// Only new ordinary texts. Whitelisting avoids acknowledging disappearing, view-once,
// edited, forwarded or future control messages, even if they have an m.text fallback.
internal fun isOrdinaryDeliveryText(content: JSONObject): Boolean {
    if (content.opt("msgtype") != "m.text" || (content.opt("body") as? String).isNullOrBlank()) return false
    return content.keys().asSequence().all {
        it in setOf("body", "msgtype", "format", "formatted_body", "m.mentions")
    }
}

internal fun verifiedDeliveryPeer(room: MessengerRoom, own: String, sender: String): Boolean =
    own.isNotBlank() && sender.isNotBlank() && sender != own && !room.isGroup && room.peerId == sender &&
        room.encrypted && room.peerVerified && room.membership == MessengerMembership.Joined

internal data class DeliveryCandidate(val room: String, val peer: String, val event: String, val at: Long) {
    fun current(since: Long, now: Long = System.currentTimeMillis()): Boolean =
        since > 0 && now >= since && at >= since && at in (now - DELIVERY_AGE)..(now + 30_000L) &&
            isDeliveredEventId(event)
}

// Only accessed under the repository's session mutex. Never persisted, never retried after account changes.
internal class DeviceDeliveryQueue {
    private val waiting = linkedMapOf<String, DeliveryCandidate>()
    private var active = false

    /** Returns true only when a new drain task must be started. */
    fun offer(candidate: DeliveryCandidate): Boolean {
        if (waiting.size >= DELIVERY_QUEUE || candidate.event in waiting) return false
        waiting[candidate.event] = candidate
        if (active) return false
        active = true
        return true
    }

    fun next(): List<DeliveryCandidate> {
        val first = waiting.values.firstOrNull() ?: run { active = false; return emptyList() }
        val batch = waiting.values.asSequence().filter { it.room == first.room && it.peer == first.peer }.take(DELIVERY_BATCH).toList()
        batch.forEach { waiting.remove(it.event) }
        return batch
    }
}

// A notice has no read marker, message text, sender/device name, link, count of unread messages or clock.
internal fun encryptedDeliveryContent(ids: List<String>): JSONObject {
    require(ids.size in 1..DELIVERY_BATCH && ids.all(::isDeliveredEventId) && ids.distinct().size == ids.size)
    return JSONObject().put("msgtype", "m.notice").put("body", DEVICE_DELIVERY_BODY)
        .put(DEVICE_DELIVERY_FIELD, JSONArray(ids))
}

internal fun deliveryTargets(content: JSONObject): Set<String>? {
    if (content.opt("msgtype") != "m.notice" || content.opt("body") != DEVICE_DELIVERY_BODY ||
        content.keys().asSequence().any { it !in setOf("body", "msgtype", DEVICE_DELIVERY_FIELD, "m.mentions") }) return null
    val targets = content.optJSONArray(DEVICE_DELIVERY_FIELD) ?: return null
    if (targets.length() !in 1..DELIVERY_BATCH) return null
    val result = mutableSetOf<String>()
    for (index in 0 until targets.length()) {
        val value = targets.opt(index) as? String ?: return null
        if (!isDeliveredEventId(value) || !result.add(value)) return null
    }
    return result
}

internal fun MessengerMessage.canShowDeviceDelivery(): Boolean =
    own && delivery == MessengerDelivery.Sent && isDeliveredEventId(id) && text.isNotBlank() &&
        attachment == null && poll == null && location == null && expiresAt == null && !forwarded &&
        !callRecord && !edited && replyToId == null
