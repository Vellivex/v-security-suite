package com.vellivex.messenger

import org.json.JSONObject

/**
 * Recognise a previously authenticated invitation when its media keys have
 * expired. This bounded index belongs to a single live repository connection.
 * Never store an invitation, a relay call ID, event body or media credential.
 */
internal class MessengerCallHistory {
    private data class Identity(val room: String, val owner: String, val id: String, val sender: String,
        val timestamp: Long, val peer: String?, val memberships: List<String>)
    private data class Record(val video: Boolean, val expiry: Long)
    private val known = linkedMapOf<Identity, Record>()

    private fun identity(room: MessengerRoom, owner: String, id: String, sender: String, at: Long,
        own: Boolean): Identity? {
        if (!room.encrypted || !room.peerVerified || room.selfNotes || room.contactKeyChanged ||
            room.contactComparison.requiresCheck || room.membership != MessengerMembership.Joined ||
            own != (owner == sender) || !id.startsWith('$') || id.length !in 2..512 || at <= 0L) return null
        val memberships = if (room.isGroup) {
            if (!room.canReadHistory || room.members.size != 3 ||
                room.members.none { it.userId == owner } || room.members.none { it.userId == sender } ||
                room.members.any { !it.verified || it.membership != MessengerMembership.Joined }) return null
            room.members.sortedBy { it.userId }.map { it.membershipEvent ?: return null }
        } else {
            if (room.peerId == null || room.peerId == owner || !own && room.peerId != sender) return null
            emptyList()
        }
        return Identity(room.id, owner, id, sender, at, room.peerId, memberships)
    }

    fun record(room: MessengerRoom, owner: String, id: String, sender: String, at: Long,
        own: Boolean, content: JSONObject) {
        if (!content.has(CALL_INVITE_KEY) && !content.has(GROUP_CALL_FIELD)) return
        if (content.has("m.relates_to") || content.has(CALL_INVITE_KEY) && content.has(GROUP_CALL_FIELD)) return
        val event = identity(room, owner, id, sender, at, own) ?: return
        val record = if (room.isGroup) {
            val invite = parseMessengerGroupCallEvent(content, room, sender, at)?.takeIf { it.isInvitation } ?: return
            Record(invite.call.video, invite.call.expiresAt)
        } else {
            val invite = parseMessengerCallInvite(content) ?: return
            val callee = if (own) room.peerId ?: return else owner
            if (!invite.isCurrent(room.id, sender, callee, at)) return
            Record(invite.video, invite.expiresAt)
        }
        synchronized(known) {
            if (event in known) return
            if (known.size >= 256) known.remove(known.keys.first())
            known[event] = record
        }
    }

    fun prior(room: MessengerRoom, owner: String, id: String, sender: String, at: Long, own: Boolean,
        delivery: MessengerDelivery, now: Long = System.currentTimeMillis()): MessengerMessage? {
        val event = identity(room, owner, id, sender, at, own) ?: return null
        val prior = synchronized(known) { known[event] } ?: return null
        if (now < prior.expiry || delivery != (if (own) MessengerDelivery.Sent else MessengerDelivery.Received)) return null
        val direction = if (own) "Outgoing" else "Incoming"
        val group = if (room.isGroup) "group " else ""
        val type = if (prior.video) "video" else "voice"
        return MessengerMessage(id, sender, "$direction $group$type call", at, own, delivery,
            callRecord = true, automaticProtected = true)
    }

    fun clear() = synchronized(known) { known.clear() }
}
