package com.vellivex.messenger

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

// All of this metadata goes INSIDE the existing encrypted timed message. Never use
// the identifiers as room state, transaction IDs, notifications or lookup keys.
internal const val PRIVATE_THREAD_FIELD = "com.vellivex.private_thread"
private val threadNonce = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

internal fun validThreadName(name: String) = name.length in 1..48 && name == name.trim() &&
    name.all { it.isLetterOrDigit() || it in " ._&'()-" }

internal fun privateThreadPrefix(title: String) = "Group · " + title +
    "\nReply here privately or open Private groups to reply to all.\n\n"

internal data class PrivateThread(
    val id: String, val creator: String, val title: String, val members: List<String>,
) {
    override fun toString() = "PrivateThread(redacted)"

    fun validFor(owner: String): Boolean {
        if (members.size !in 3..GROUP_MAX_MEMBERS || owner !in members || creator !in members ||
            !threadNonce.matches(id) || !validThreadName(title)) return false
        val server = owner.substringAfter(':')
        return members.zipWithNext().all { (a, b) -> a < b } &&
            members.all { matrixUserId(it) == it && it.substringAfter(':') == server }
    }

    fun covers(owner: String, rooms: List<MessengerRoom>) = validFor(owner) &&
        rooms.size + 1 == members.size && (rooms.map { it.peerId.orEmpty() } + owner).sorted() == members

    // Retain an unambiguous warning in older clients and in the direct chat.
    fun prefix() = privateThreadPrefix(title)

    companion object {
        fun create(owner: String, title: String, rooms: List<MessengerRoom>) =
            PrivateThread(UUID.randomUUID().toString(), owner, title, (rooms.map { it.peerId.orEmpty() } + owner).sorted())
                .takeIf { it.validFor(owner) }
    }
}

internal data class PrivateThreadPost(val thread: PrivateThread, val post: String = UUID.randomUUID().toString()) {
    override fun toString() = "PrivateThreadPost(redacted)"

    fun encode() = JSONObject().put("version", 1).put("id", thread.id).put("creator", thread.creator)
        .put("title", thread.title).put("members", JSONArray(thread.members)).put("post", post)

    fun allows(text: String) = threadNonce.matches(post) && privateCopyTextAllowed(text) &&
        !text.contains("||") && privateCopyTextAllowed(thread.prefix() + text)

    // There is no plaintext fallback on an oversize or malformed copy.
    fun content(owner: String, peer: String, text: String, expiry: ChatExpiry): JSONObject? {
        if (!thread.validFor(owner) || peer == owner || peer !in thread.members || !allows(text)) return null
        return timedTextContent(thread.prefix() + text, expiry).put(PRIVATE_THREAD_FIELD, encode())
            .takeIf { it.toString().encodeToByteArray().size <= 32 * 1024 }
    }
}

internal fun readThreadPost(original: JSONObject, owner: String, peer: String, sender: String,
    body: String): PrivateThreadPost? {
    if (peer == owner || sender != owner && sender != peer || original.has("m.relates_to") ||
        original.has(FORWARDED_FIELD) || original.has(VIEW_ONCE_FIELD) ||
        original.optJSONObject(EXPIRY_FIELD)?.length() != 3) return null
    val meta = original.optJSONObject(PRIVATE_THREAD_FIELD) ?: return null
    if (meta.length() != 6 || meta.opt("version") != 1) return null
    val array = meta.optJSONArray("members") ?: return null
    if (array.length() !in 3..GROUP_MAX_MEMBERS) return null
    val members = List(array.length()) { array.opt(it) as? String ?: return null }
    val group = PrivateThread(meta.opt("id") as? String ?: return null, meta.opt("creator") as? String ?: return null,
        meta.opt("title") as? String ?: return null, members)
    if (!group.validFor(owner) || peer !in members || !body.startsWith(group.prefix())) return null
    return PrivateThreadPost(group, meta.opt("post") as? String ?: return null)
        .takeIf { it.allows(body.removePrefix(group.prefix())) }
}

internal class PrivateThreadRow(val info: PrivateThreadPost, val source: MessengerRoom, val message: MessengerMessage) {
    override fun toString() = "PrivateThreadRow(redacted)"
    val text get() = message.text.removePrefix(info.thread.prefix())

    fun visible(state: MessengerState, owner: String, policy: MessengerSafetyPolicy, now: Long): Boolean {
        val row = message
        if (!state.matchesPrivateCopy(owner, source) || policy.visibleRoom(source) != source ||
            row.expiresAt == null || row.expiresAt <= now || row.bodyCovered || row.edited || row.forwarded ||
            row.attachment != null || row.replyToId != null || !row.id.startsWith('$') ||
            row.own != (row.sender == owner) || row.sender != owner && row.sender != source.peerId ||
            !policy.allows(source.id, row.sender, row.id, row.timestampMillis)) return false
        val current = policy.messageDeadline(source, row, now)
        return !current.bodyCovered && (current.expiresAt ?: 0L) > now
    }
}

// A reply cannot create a thread. Require a live, authenticated post from the
// creator for the EXACT roster. A later post with the same ID cannot add someone.
internal fun privateThreads(rows: List<PrivateThreadRow>): Map<PrivateThread, List<PrivateThreadRow>> {
    val result = linkedMapOf<PrivateThread, List<PrivateThreadRow>>()
    for ((_, items) in rows.groupBy { it.info.thread.creator to it.info.thread.id }) {
        val group = items.first().info.thread
        if (items.any { it.info.thread != group }) continue
        val unique = items.groupBy { it.message.sender to it.info.post }.values.mapNotNull { copies ->
            val sample = copies.first()
            if (copies.any { it.text != sample.text }) null else copies.minBy { it.message.expiresAt ?: 0L }
        }
        if (unique.none { it.message.sender == group.creator }) continue
        result[group] = unique.sortedByDescending { it.message.timestampMillis }
    }
    return result
}

internal fun MessengerState.threadRecipients(owner: String, thread: PrivateThread): List<MessengerRoom>? {
    if (!thread.validFor(owner)) return null
    val matches = contactChecks(owner).filter { matchesPrivateCopy(owner, it) }.groupBy { it.peerId }
    return thread.members.filterNot { it == owner }.map { matches[it]?.singleOrNull() ?: return null }
}

// Only a typed rate refusal of the room write can request another attempt.
// A lost response, cancelled operation or unknown send state ends this batch.
// Keep the wait outside the repository gate so App Lock and trust changes win.
internal suspend fun sendWithCopyLimit(
    current: () -> Boolean,
    waitForLimit: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    submit: suspend (refused: (ULong?) -> Unit) -> Boolean,
): Boolean {
    repeat(3) { attempt ->
        if (!current()) return false
        var pause: Long? = null
        val accepted = submit { after ->
            val requested = after ?: 5_000uL
            if (requested <= 30_000uL) pause = maxOf(5_000L, requested.toLong()) + 200L
        }
        if (accepted) return true
        val delayMillis = pause ?: return false
        if (attempt == 2 || !current()) return false
        waitForLimit(delayMillis)
    }
    return false
}
