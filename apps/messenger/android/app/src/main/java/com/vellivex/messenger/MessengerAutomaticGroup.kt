// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.AesGcmJce
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal const val AUTOMATIC_GROUP_FIELD = "com.vellivex.automatic.group.v1"
private const val GROUP_KEY = "com.vellivex.automatic.group-key.v1"
private const val INLINE_LIMIT = 42_000
private const val BUNDLE_LIMIT = 1_048_576
private val encoder = Base64.getEncoder()
private val decoder = Base64.getDecoder()

private fun groupWrapper(field: String, value: JSONObject): String = JSONObject().put("msgtype", "m.text")
    .put("body", AUTOMATIC_NOTICE).put(AUTOMATIC_GROUP_FIELD, JSONObject().put(field, value)).toString()

private fun JSONObject.groupPayload(field: String): JSONObject? {
    if (length() != 3 || opt("msgtype") != "m.text" || opt("body") != AUTOMATIC_NOTICE) return null
    val payload = optJSONObject(AUTOMATIC_GROUP_FIELD) ?: return null
    return payload.takeIf { it.length() == 1 }?.optJSONObject(field)
}

private fun groupBytes(value: String, min: Int, max: Int): ByteArray {
    require(value.length in 1..((max + 2) / 3 * 4))
    val bytes = decoder.decode(value)
    require(bytes.size in min..max && encoder.encodeToString(bytes) == value)
    return bytes
}

private fun validJoin(join: String) = join.length in 2..255 && join.startsWith('$') && join.all { it.code in 33..126 }

private fun MessengerRoom.joinedGroup(owner: String): Map<String, String> {
    require(isGroup && !selfNotes && peerId == null && membership == MessengerMembership.Joined &&
        encrypted && canReadHistory && !contactKeyChanged && !contactComparison.requiresCheck && id.startsWith('!') && id.length in 2..255)
    require(members.size in 1..GROUP_MAX_MEMBERS && members.distinctBy { it.userId }.size == members.size)
    val joined = sortedMapOf<String, String>()
    for (entry in members) {
        require(entry.verified && matrixUserId(entry.userId) == entry.userId &&
            entry.userId.substringAfter(':') == owner.substringAfter(':'))
        if (entry.membership != MessengerMembership.Joined) continue
        val join = requireNotNull(entry.membershipEvent)
        require(validJoin(join) && join !in joined.values)
        joined[entry.userId] = join
    }
    require(owner in joined && (peerVerified || joined.size == 1))
    return joined
}

private fun Map<String, String>.roster() = JSONArray().also { array ->
    for ((user, join) in this) array.put(JSONArray().put(user).put(join))
}

private fun readRoster(array: JSONArray, owner: String): Map<String, String> {
    require(array.length() in 2..GROUP_MAX_MEMBERS)
    val roster = sortedMapOf<String, String>()
    repeat(array.length()) { index ->
        val entry = array.getJSONArray(index)
        val user = entry.get(0) as String
        val join = entry.get(1) as String
        require(entry.length() == 2 && user > (if (roster.isEmpty()) "" else roster.lastKey()) && matrixUserId(user) == user &&
            user.substringAfter(':') == owner.substringAfter(':') && validJoin(join) && join !in roster.values)
        roster[user] = join
    }
    return roster
}

private fun groupBinding(room: String, sender: String, roster: Map<String, String>): String =
    protectedDigest(JSONArray().put(AUTOMATIC_GROUP_FIELD).put(room).put(sender).put(roster.roster()).toString())

/**
 * Only oversized bundles use the media server. Matrix v2 checks ciphertext integrity before
 * decryption. A second digest inside the authenticated event checks the returned bundle
 * before parsing. The file contains only routing data, encrypted packets and AEAD ciphertext.
 */
internal fun automaticGroupReference(content: JSONObject, server: String): IncomingMedia? {
    val ref = content.groupPayload("reference") ?: return null
    val size = ref.opt("size")
    if (server.isBlank() || ref.length() != 3 || (size !is Int && size !is Long) ||
        (size as Number).toLong() !in (INLINE_LIMIT + 1L)..BUNDLE_LIMIT.toLong() ||
        !strictProtectedMediaFile(ref.optJSONObject("file"))) return null
    val digest = ref.opt("digest") as? String ?: return null
    try { groupBytes(digest, 32, 32) } catch (_: IllegalArgumentException) { return null }
    val file = MatrixMediaFile.parse(ref.getJSONObject("file"), server) ?: return null
    val meta = attachmentMetadata("bundle", "application/octet-stream", size.toLong(), false, null)
    return IncomingMedia(meta, "", file)
}

/**
 * One Matrix event, one content encryption, one authenticated libsignal key delivery per joined
 * recipient. Only fresh verified pair sessions in this room may be supplied. The caller must
 * serialize session changes, persist before sending, then mark each packet delivered together.
 */
internal class AutomaticGroup private constructor(
    private val owner: String,
    private val sender: String,
    private val binding: String,
    private val ciphertext: String,
    val packets: List<AutomaticPacket>,
    val historical: Boolean,
    private val wire: String,
    val onlySenderMembershipChanged: Boolean = false,
) {
    override fun toString() = "AutomaticGroup(private)"

    fun inlineContent(): String? = wire.takeIf { it.encodeToByteArray().size <= INLINE_LIMIT }

    fun upload(): MatrixMediaUpload {
        require(inlineContent() == null && sender == owner)
        val bytes = wire.encodeToByteArray()
        return try { MatrixMediaUpload.seal(bytes) } finally { bytes.fill(0) }
    }

    fun referenceContent(file: JSONObject, server: String): String {
        require(inlineContent() == null && sender == owner)
        val ref = JSONObject().put("size", wire.encodeToByteArray().size).put("digest", protectedDigest(wire))
            .put("file", file)
        return groupWrapper("reference", ref).also { result ->
            require(result.encodeToByteArray().size <= INLINE_LIMIT &&
                automaticGroupReference(JSONObject(result), server) != null)
        }
    }

    fun abandon(sessions: Map<String, AutomaticConversation>) {
        if (sender != owner) return
        packets.forEach { sessions[it.recipient]?.abandon(it) }
    }

    fun events(owner: String, id: String, time: Long, expiry: Long): List<AutomaticEvent> {
        if (owner != this.owner || !validJoin(id) || time <= 0L || expiry <= time) return emptyList()
        return packets.filter { owner == sender || it.recipient == owner }
            .map { AutomaticEvent(it, id, time, expiry, owner == sender) }
    }

    // The inner key is accepted only from session.clear(event). A key packet is never a chat row.
    fun open(event: AutomaticEvent, clear: JSONObject): JSONObject? {
        if (event.toDevice || event.own != (sender == owner) ||
            (sender != owner && event.packet.recipient != owner) ||
            packets.none { it.reference == event.packet.reference } || clear.length() != 1) return null
        val key = clear.optJSONObject(GROUP_KEY) ?: return null
        if (key.length() != 2 || key.opt("digest") != protectedDigest(binding + "." + ciphertext)) return null
        return try {
            val raw = groupBytes(key.get("key") as String, 32, 32)
            val decrypted = try {
                AesGcmJce(raw).decrypt(groupBytes(ciphertext, 30, AUTOMATIC_MAX_CONTENT + 28),
                    binding.encodeToByteArray())
            } finally { raw.fill(0) }
            try { JSONObject(decrypted.decodeToString(throwOnInvalidSequence = true)) } finally { decrypted.fill(0) }
        } catch (_: Exception) { null }
    }

    companion object {
        fun seal(room: MessengerRoom, owner: String, sessions: Map<String, AutomaticConversation>,
            content: JSONObject, now: Long, expires: Long): AutomaticGroup {
            val members = room.joinedGroup(owner)
            val peers = members.keys - owner
            require(now > 0 && expires > now && room.canPost && peers.isNotEmpty() && sessions.keys == peers)
            for ((peer, session) in sessions) {
                require(session.ready && !session.pending && session.pair.room == room.id &&
                    session.pair.owner == owner && session.pair.peer == peer)
            }

            val binding = groupBinding(room.id, owner, members)
            val raw = ByteArray(32).also(SecureRandom()::nextBytes)
            val clear = content.toString().encodeToByteArray()
            val ciphertext: String
            val key: JSONObject
            try {
                require(clear.size in 2..AUTOMATIC_MAX_CONTENT)
                ciphertext = encoder.encodeToString(AesGcmJce(raw).encrypt(clear, binding.encodeToByteArray()))
                key = JSONObject().put(GROUP_KEY, JSONObject().put("key", encoder.encodeToString(raw))
                    .put("digest", protectedDigest(binding + "." + ciphertext)))
            } finally {
                clear.fill(0)
                raw.fill(0)
            }
            val packets = mutableListOf<AutomaticPacket>()
            try {
                val array = JSONArray()
                for (peer in peers) {
                    val packet = sessions.getValue(peer).seal(key, now, expires)
                    packets += packet
                    array.put(JSONObject(packet.content()))
                }
                val body = JSONObject().put("room", room.id).put("sender", owner)
                    .put("joined", members.roster()).put("ciphertext", ciphertext).put("packets", array)
                val wire = groupWrapper("bundle", body)
                require(wire.encodeToByteArray().size <= BUNDLE_LIMIT)
                return AutomaticGroup(owner, owner, binding, ciphertext, packets, false, wire)
            } catch (error: Exception) {
                packets.forEach { sessions.getValue(it.recipient).abandon(it) }
                throw error
            }
        }

        fun read(content: JSONObject, room: MessengerRoom, owner: String, sender: String, server: String,
            downloaded: ByteArray? = null, previousLabels: Set<String> = emptySet()): AutomaticGroup? {
            return try {
                val current = room.joinedGroup(owner)
                require(owner.substringAfter(':') == server)
                val wire = if (downloaded != null) {
                    val ref = requireNotNull(automaticGroupReference(content, server))
                    require(downloaded.size.toLong() == ref.meta.size && downloaded.size > INLINE_LIMIT)
                    val decoded = downloaded.decodeToString(throwOnInvalidSequence = true)
                    require(protectedDigest(decoded) == content.groupPayload("reference")?.opt("digest"))
                    decoded
                } else content.toString().also { require(it.encodeToByteArray().size <= INLINE_LIMIT) }
                val body = requireNotNull(JSONObject(wire).groupPayload("bundle"))
                require(body.length() == 5 && body.opt("room") == room.id && body.opt("sender") == sender)
                val members = readRoster(body.getJSONArray("joined"), owner)
                // Only cached keys are usable for historical rosters, including a member
                // leaving or changing their profile. A new member or a local leave/rejoin
                // never gains access to an earlier roster's keys.
                require(sender in members && (members[owner] == current[owner] ||
                    members.getValue(owner) in previousLabels))
                val peers = members.keys - sender
                val cipher = body.get("ciphertext") as String
                groupBytes(cipher, 30, AUTOMATIC_MAX_CONTENT + 28)
                val array = body.getJSONArray("packets")
                require(array.length() == peers.size)
                val packets = peers.mapIndexed { index, peer ->
                    val packet = requireNotNull(AutomaticPacket.read(array.getJSONObject(index)))
                    require(packet.kind == "data" && packet.sender == sender && packet.recipient == peer)
                    packet
                }
                AutomaticGroup(owner, sender, groupBinding(room.id, sender, members), cipher, packets,
                    members != current, wire, members != current && owner != sender && sender in current &&
                        members - sender == current - sender)
            } catch (_: Exception) { null }
        }
    }
}
