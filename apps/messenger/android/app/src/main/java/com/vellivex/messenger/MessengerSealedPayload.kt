// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// These controls need the SDK-authenticated Matrix event, device or state
// pointer. User messages, including private roster deliveries, fail closed
// inside the sealed route if validation or delivery fails.
internal fun sealedPayloadAllowed(content: JSONObject): Boolean =
    !content.automaticEnvelope() && !content.has(SEALED_CONTROL) && !content.has(PROTECTED_FIELD) &&
        !content.has(GROUP_LABEL_FIELD) && !content.has(GROUP_PROFILE_FIELD) &&
        !content.has(SHARED_TIMER_FIELD) && !content.has(CALL_INVITE_KEY) && !content.has(GROUP_CALL_FIELD)

// The event ID is visible only inside the authenticated payload and on the
// participating phones. The delivery service gets an independent random ID
// for every recipient. A peer cannot choose another sender's local event ID.
internal fun sealedEventId(room: String, sender: String, reference: String): String {
    require(reference.isNotBlank() && reference.encodeToByteArray(throwOnInvalidSequence = true).size <= 512)
    val digest = protectedDigest(JSONArray(listOf("com.vellivex.sealed.event.v1", room, sender, reference)).toString())
    return "\$sealed-" + digest.replace('+','-').replace('/','_').removeSuffix("=")
}

internal class SealedRow(
    val id: String, val peer: String, val content: JSONObject, val own: Boolean, val at: Long,
    val expires: Long, val checkpoint: String, val roster: String
) {
    override fun toString() = "SealedRow(private)"
}

internal fun JSONObject.sealedRow(peer: String) = SealedRow(
    getString("event"), peer, JSONObject(getJSONObject("content").toString()), getBoolean("own"),
    getLong("at"), getLong("expires"), getString("checkpoint"), getString("roster")
)

// Reopening a JSONObject may change its member order. Compare all nested
// members, including edits, replies, timer values and attachment descriptors.
internal fun sealedContentMatches(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> a.length() == b.length() &&
        a.keys().asSequence().all { b.has(it) && sealedContentMatches(a.get(it), b.get(it)) }
    a is JSONArray && b is JSONArray -> a.length() == b.length() &&
        (0 until a.length()).all { sealedContentMatches(a.get(it), b.get(it)) }
    (a is Int || a is Long) && (b is Int || b is Long) -> (a as Number).toLong() == (b as Number).toLong()
    else -> a == b
}

internal fun sealedPayloadExpiry(content: JSONObject, at: Long, server: String, group: Boolean): Long {
    require(sealedPayloadAllowed(content) && at > 0 && content.opt("body") is String &&
        content.toString().encodeToByteArray(throwOnInvalidSequence = true).size in 2..AUTOMATIC_MAX_CONTENT)
    require(!group || (!content.has(PRIVATE_ROSTER_FIELD) && !content.has(PRIVATE_THREAD_FIELD)))
    val expires = automaticExpiry(content, at)
    when {
        content.has(PRIVATE_ROSTER_FIELD) -> Unit // privateRosterExpiry checked the envelope
        isProtectedMediaContent(content) -> {
            val media = requireNotNull(parseProtectedMedia(content, at, server, at))
            require((media.expiresAt ?: Long.MAX_VALUE) == expires)
        }
        content.has(EXPIRY_FIELD) -> {
            val timed = parseTimedText(content, at)?.expiresAt ?: parseTimedCard(content, at, at)?.expiresAt
            require(timed == expires && content.getJSONObject(EXPIRY_FIELD).length() == 3)
        }
        content.has(DEVICE_DELIVERY_FIELD) -> require(content.opt("msgtype") == "m.notice")
        content.opt("msgtype") == "m.location" -> require(content.length() == 3 &&
            MessengerLocation.parse(content.get("geo_uri") as String) != null)
        else -> require(content.opt("msgtype") == "m.text" && (content.get("body") as String).isNotBlank())
    }
    return expires
}

// A short-lived view used only inside AutomaticChannels.change. In particular,
// no network operation can begin until the complete fan-out has been saved.
internal class SealedChannel(
    private val info: MessengerRoom, private val owner: String, private val sessions: Map<String, AutomaticConversation>
) {
    private val peers = if (info.isGroup) sealedGroupPeers(info, owner) else info.automaticPeers(owner)
    val roster = if (info.isGroup) sealedGroupBinding(info, owner) else ""
    init {
        check(!info.selfNotes && peers.isNotEmpty())
        if (!info.isGroup) check(info.canPost && sessions.keys == peers)
    }

    fun session(peer: String): AutomaticConversation {
        check(peer in peers)
        val current = sessions.getValue(peer)
        check(current.pair.owner == owner && current.pair.peer == peer && current.pair.room == info.id)
        return current
    }

    fun box(peer: String) = session(peer).sealedMailbox()

    private fun available() = peers.filter { sessions[it]?.ready == true }

    fun prepare(content: JSONObject, now: Long, checkpoint: String, reference: String): Map<String, SealedMail> {
        check(info.canPost && !info.sharedTimerUnavailable && !info.earlierTimersUnavailable)
        val boxes = peers.associateWith { peer ->
            val channel = session(peer)
            check(channel.ready && !channel.pending)
            channel.sealedMailbox().also { box ->
                box.filter(now) { true }
                val status = box.status(roster)
                check(status.automaticReady && !status.pending && !status.automaticPending)
            }
        }
        val messages = linkedMapOf<String, SealedMail>()
        try {
            for ((peer, box) in boxes) messages[peer] = box.prepare(content, now, checkpoint, roster, reference)
            return messages
        } catch (failure: Throwable) {
            // These bytes have never left the phone. Keep each ratchet advanced
            // but never present a partial local build as a pending delivery.
            for ((peer, mail) in messages) boxes.getValue(peer).discard(mail.id)
            throw failure
        }
    }

    fun pending(now: Long): Map<String, SealedMail> = buildMap {
        for (peer in available()) box(peer).automaticPending(now)?.let { put(peer, it) }
    }

    fun matches(content: JSONObject, now: Long, reference: String? = null): Boolean {
        val pending = pending(now)
        val first = pending.values.firstOrNull() ?: return false
        val event = first.eventId ?: return false
        if (reference != null && event != sealedEventId(info.id, owner, reference)) return false
        // A crash during a multi-file save must not release a partial build.
        // Every member needs either its original envelope or its sent receipt.
        return info.canPost && peers.all { peer ->
            if (sessions[peer]?.ready != true) return@all false
            val box = box(peer)
            val mail = pending[peer]
            if (mail == null) box.hasEvent(event)
            else mail.eventId == event && mail.roster == roster && mail.at == first.at &&
                mail.expires == first.expires && box.status(roster).automaticReady && box.matches(content)
        }
    }

    fun canSend(peer: String, mail: SealedMail, now: Long): Boolean {
        if (!info.canPost || info.sharedTimerUnavailable || info.earlierTimersUnavailable ||
            peer !in peers || mail.roster != roster || session(peer).pending) return false
        val box = box(peer)
        return if (mail.eventId != null)
            box.status(roster).automaticReady && box.automaticPending(now)?.same(mail) == true
        else roster.isEmpty() && box.pending(now)?.same(mail) == true
    }

    fun rows(now: Long): List<SealedRow> = available().flatMap { box(it).rows(now) }
        .filter { it.roster == roster }.distinctBy { it.id }.sortedBy { it.at }

    fun prune(now: Long, keep: (SealedRow) -> Boolean) {
        for (peer in available()) box(peer).prune(now) { it.roster != roster || keep(it) }
    }

    override fun toString() = "SealedChannel(private)"
}
