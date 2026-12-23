package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

internal const val DEVICE_DELIVERY_FIELD = "com.vellivex.delivery.v1"
private const val DEVICE_DELIVERY_BODY = "Device delivery confirmation"
private const val DELIVERY_BATCH = 16
private const val DELIVERY_QUEUE = 64
private const val DELIVERY_AGE = 10L * 60 * 1000
private const val DELIVERY_CLOCK_LEAD = 30_000L
// Large rooms stagger their encrypted confirmations and batch multiple senders
// only when the complete, individually approved membership is identical.
internal const val GROUP_DELIVERY_LIMIT = GROUP_MAX_MEMBERS
internal const val GROUP_DELIVERY_BATCH_MS = 5_200L
private const val DELIVERY_ROSTER = "com.vellivex.delivery.roster.v1"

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

// A receipt covers an authenticated encrypted event, never a fetch from the media server.
// Match only the standard envelopes the app emits. Reject future controls and unusual metadata.
internal fun isOrdinaryDeliveryMedia(content: JSONObject, server: String): Boolean =
    parseOrdinaryMedia(content, server) != null

// Validate the encrypted media envelope identically for receipts and nested timed content.
// Only top-level, ordinary media can qualify for a delivery receipt.
internal fun parseOrdinaryMedia(content: JSONObject, server: String): IncomingMedia? {
    val type = content.opt("msgtype") as? String ?: return null
    if (type !in setOf("m.image", "m.video", "m.audio", "m.file")) return null
    val ordinary = setOf("msgtype", "body", "info", "filename", "file", "m.mentions")
    val voice = type == "m.audio" && content.has("org.matrix.msc3245.voice")
    val allowed = if (voice) ordinary + setOf("org.matrix.msc3245.voice", "org.matrix.msc1767.audio") else ordinary
    if (content.keys().asSequence().any { it !in allowed }) return null
    val body = content.opt("body") as? String ?: return null
    val name = content.opt("filename") as? String ?: return null
    if (name.isBlank() || name.length > 120 || body.isBlank() || body.length > 1024 ||
        body.encodeToByteArray().size > 1024 || messengerTransferName(body) != null) return null
    val info = content.optJSONObject("info") ?: return null
    if (info.keys().asSequence().any { it !in setOf("size", "mimetype", "duration") }) return null
    val mime = info.opt("mimetype") as? String ?: return null
    val size = info.opt("size")
    if (size !is Long && size !is Int) return null
    val duration = info.opt("duration")
    if (info.has("duration") && duration !is Long && duration !is Int) return null
    val meta = try {
        attachmentMetadata(name, mime, (size as Number).toLong(), voice, (duration as? Number)?.toLong())
    } catch (_: IllegalArgumentException) { return null }
    if (meta.name != name || meta.mimeType != mime || mediaMessageType(meta.kind) != type ||
        (info.has("duration") && meta.durationMillis == null)) return null
    if (voice) {
        val audio = content.optJSONObject("org.matrix.msc1767.audio") ?: return null
        if (content.optJSONObject("org.matrix.msc3245.voice")?.length() != 0 || audio.length() != 2 ||
            audio.opt("duration") != duration || audio.optJSONArray("waveform")?.length() != 0) return null
    }
    val file = content.optJSONObject("file") ?: return null
    if (file.keys().asSequence().any { it !in setOf("url", "key", "iv", "hashes", "v") } ||
        file.optJSONObject("hashes")?.length() != 1 || file.optJSONObject("key")?.length() != 5) return null
    val parsed = MatrixMediaFile.parse(file, server) ?: return null
    return IncomingMedia(meta, body.takeUnless { it == name }.orEmpty(), parsed)
}

internal fun verifiedDeliveryPeer(room: MessengerRoom, own: String, sender: String): Boolean =
    own.isNotBlank() && sender.isNotBlank() && sender != own && !room.isGroup && !room.selfNotes && room.peerId == sender &&
        room.encrypted && room.peerVerified && !room.contactKeyChanged && room.membership == MessengerMembership.Joined

// A rejoin (even by the same account) or membership update requires a fresh opt-in.
// Persist only an account-scoped Keystore tag of this value. The wire format carries
// the existing join IDs inside the encrypted notice and no names or device IDs.
internal data class GroupDeliveryAudience(val room: String, private val joins: List<Pair<String, String>>) {
    fun contains(user: String) = joins.any { it.first == user }
    fun preferenceScope(): String = JSONArray().put(DELIVERY_ROSTER).put(room).apply {
        joins.forEach { put(JSONArray().put(it.first).put(it.second)) }
    }.toString()
    fun batchDelay(own: String): Long {
        if (joins.size <= 10) return GROUP_DELIVERY_BATCH_MS
        val position = joins.indexOfFirst { it.first == own }
        require(position >= 0)
        return GROUP_DELIVERY_BATCH_MS + position * 110L
    }
    // Preserve the original format for older clients. Larger rooms use a
    // compact roster fingerprint inside the encrypted notice, independent of
    // event ID lengths. Include every account and its exact join revision.
    fun revisions(): JSONArray {
        if (joins.size <= 10) return JSONArray(joins.map { it.second })
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(preferenceScope().encodeToByteArray())
        return JSONArray().put("roster-sha256-v1").put(java.util.Base64.getEncoder().encodeToString(hash))
    }
    fun matches(values: JSONArray?): Boolean {
        val expected = revisions()
        return values != null && values.length() == expected.length() &&
            (0 until expected.length()).all { values.opt(it) == expected.opt(it) }
    }
    override fun toString() = "GroupDeliveryAudience(private)"
}

internal fun MessengerRoom.groupDeliveryAudience(own: String?): GroupDeliveryAudience? {
    if (!isGroup || selfNotes || peerId != null || !encrypted || !peerVerified || contactKeyChanged ||
        !canReadHistory || membership != MessengerMembership.Joined || own == null ||
        members.size !in 2..GROUP_DELIVERY_LIMIT || members.none { it.userId == own } ||
        members.distinctBy { it.userId }.size != members.size ||
        members.distinctBy { it.membershipEvent }.size != members.size ||
        members.any { !it.verified || it.membership != MessengerMembership.Joined ||
            it.membershipEvent?.let(::isDeliveredEventId) != true || matrixUserId(it.userId) != it.userId ||
            it.userId.substringAfter(':') != own.substringAfter(':') }) return null
    return GroupDeliveryAudience(id, members.sortedBy { it.userId }.map { it.userId to requireNotNull(it.membershipEvent) })
}

// DeliveryCandidate.current accepts the boundary itself. A delayed event callback
// must never acknowledge a row already visible when the user granted consent.
internal fun prospectiveDeliveryStart(now: Long, newestSeen: Long): Long {
    require(now > 0L && newestSeen >= 0L && newestSeen < Long.MAX_VALUE &&
        newestSeen - now <= DELIVERY_CLOCK_LEAD)
    return maxOf(now, newestSeen + 1L)
}

internal data class DeliveryCandidate(val room: String, val peer: String, val event: String, val at: Long,
    val attachment: Boolean = false, val revision: ContactKeyRevision? = null, val group: GroupDeliveryAudience? = null) {
    fun matchesKey(info: MessengerRoom): Boolean = group == null && !info.isGroup && room == info.id && peer == info.peerId && revision != null &&
        revision == info.contactKeyRevision && !info.contactKeyChanged

    fun eligible(info: MessengerRoom, own: String): Boolean = if (group == null)
        verifiedDeliveryPeer(info, own, peer) && matchesKey(info)
    else room == info.id && info.canPost && peer != own && group.contains(peer) && group == info.groupDeliveryAudience(own)

    fun current(since: Long, now: Long = System.currentTimeMillis()): Boolean =
        since > 0 && now >= since && at >= since && at in (now - DELIVERY_AGE)..(now + DELIVERY_CLOCK_LEAD) &&
            isDeliveredEventId(event)
}

// Only accessed under the repository's session mutex. Never persisted, never retried after account changes.
internal class DeviceDeliveryQueue(private val groupQueue: Boolean = false) {
    private val waiting = linkedMapOf<String, DeliveryCandidate>()
    private var active = false

    /** Returns true only when a new drain task must be started. */
    fun offer(candidate: DeliveryCandidate): Boolean {
        val capacity = if (groupQueue) GROUP_MAX_MEMBERS + DELIVERY_BATCH else DELIVERY_QUEUE
        if (waiting.size >= capacity || candidate.event in waiting) return false
        waiting[candidate.event] = candidate
        if (active) return false
        active = true
        return true
    }

    fun next(): List<DeliveryCandidate> {
        val first = waiting.values.firstOrNull() ?: run { active = false; return emptyList() }
        val batch = waiting.values.asSequence().filter {
            it.room == first.room && it.group == first.group &&
                (it.peer == first.peer || (groupQueue && first.group != null && first.group.contains(it.peer)))
        }.take(DELIVERY_BATCH).toList()
        batch.forEach { waiting.remove(it.event) }
        return batch
    }
}

// A notice has no read marker, message text, sender/device name, link, count of unread messages or clock.
internal fun encryptedDeliveryContent(ids: List<String>, group: GroupDeliveryAudience? = null): JSONObject {
    require(ids.size in 1..DELIVERY_BATCH && ids.all(::isDeliveredEventId) && ids.distinct().size == ids.size)
    return JSONObject().put("msgtype", "m.notice").put("body", DEVICE_DELIVERY_BODY)
        .put(DEVICE_DELIVERY_FIELD, JSONArray(ids))
        .apply { if (group != null) put(DELIVERY_ROSTER, group.revisions()) }
}

internal fun deliveryTargets(content: JSONObject, group: GroupDeliveryAudience? = null): Set<String>? {
    if (content.opt("msgtype") != "m.notice" || content.opt("body") != DEVICE_DELIVERY_BODY ||
        content.keys().asSequence().any { it !in setOf("body", "msgtype", DEVICE_DELIVERY_FIELD, DELIVERY_ROSTER, "m.mentions") }) return null
    if (group == null && content.has(DELIVERY_ROSTER)) return null
    if (group != null && !group.matches(content.optJSONArray(DELIVERY_ROSTER))) return null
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
    own && delivery == MessengerDelivery.Sent && isDeliveredEventId(id) &&
        (if (attachment != null) !attachment.viewOnce else text.isNotBlank() && messengerTransferName(text) == null) &&
        poll == null && location == null && expiresAt == null && !forwarded && groupRequest == null &&
        !callRecord && callInvite == null && groupCallEvent == null && !edited && replyToId == null
