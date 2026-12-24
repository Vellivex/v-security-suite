// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

// All fields below, including the common group ID and the roster itself, go
// INSIDE a protected one-to-one data packet. None is a Matrix event type,
// room, transaction ID, direct-room name, log entry or push notification.
// The service still observes pairwise communication, sizes and timing.
internal const val PRIVATE_ROSTER_FIELD = "com.vellivex.roster.v2"
internal const val PRIVATE_ROSTER_STORE = "private-roster-v2/"
private const val NOTICE = "Open this message in an updated Vellivex Messenger."
private const val MAX_AGE = 28L * 24 * 60 * 60 * 1000
private const val MAX_BOOK = 940_000 // less than MessengerProtectedStore's 950,000-byte ceiling
private const val DATA_BUDGET = 780_000 // keep space free for removals and enrolment
private const val MAX_BODY = 12 * 1024
private const val MAX_HISTORY = 250
private val noncePattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

internal enum class PrivateRosterStatus { Invited, Joining, Joined }

// Raised only before a write starts when retained deliveries leave no space.
// Never use this for malformed frames, key errors, or failed persistence.
internal class PrivateRosterCapacity : IllegalStateException("Private group storage is full")

internal data class PrivateRosterMessage(
    val id: String, val sender: String, val content: JSONObject,
    val at: Long, val expires: Long, val confirmed: Boolean = true,
    val uncertain: Boolean = false,
) {
    override fun toString() = "PrivateRosterMessage(redacted)"
}

internal data class PrivateRoster(
    val id: String, val creator: String, val title: String, val members: List<String>,
    val pending: List<String>, val readOnly: Set<String>, val status: PrivateRosterStatus,
    val messages: List<PrivateRosterMessage>, val revision: Long,
    val paused: Boolean = false,
) {
    override fun toString() = "PrivateRoster(redacted)"
}

internal class PrivateDelivery(val id: String, val peer: String, val content: JSONObject) {
    override fun toString() = "PrivateDelivery(redacted)"
}

private fun nonce() = UUID.randomUUID().toString()
private fun JSONObject.str(key: String) = get(key) as String
private fun JSONObject.number(key: String): Long {
    val value = get(key)
    require(value is Long || value is Int)
    return (value as Number).toLong()
}
private fun JSONObject.positive(key: String) = number(key).also { require(it in 1 until Long.MAX_VALUE) }
private fun JSONObject.identifier(key: String) = str(key).also { require(noncePattern.matches(it)) }
private fun JSONObject.bytes() = toString().encodeToByteArray().size
private fun JSONObject.payload(): String {
    // This layer transports an opaque descriptor, never a raw attachment. The
    // type-specific renderer must validate the descriptor before using it.
    require(length() > 0 && !has(PRIVATE_ROSTER_FIELD) && !automaticEnvelope() && !has(PROTECTED_FIELD))
    return toString().also { require(it.encodeToByteArray().size in 2..MAX_BODY) }
}

private fun JSONObject.envelope(): JSONObject {
    require(length() == 3 && opt("msgtype") == "m.text" && opt("body") == NOTICE && bytes() <= AUTOMATIC_MAX_CONTENT)
    return getJSONObject(PRIVATE_ROSTER_FIELD).also { require(it.opt("version") == 2) }
}

// Ensure automatic sessions and their local cache enforce the same absolute
// deadline as the group. Enrolment controls have no user-message payload.
internal fun privateRosterExpiry(content: JSONObject, now: Long): Long {
    val packet = content.envelope()
    return when (packet.str("kind")) {
        "post", "relay" -> packet.getJSONObject("post").positive("expires").also {
            require(it > now && it - now <= MAX_AGE + 300_000L)
        }
        "invite", "accept", "leave", "revoke", "state" -> Long.MAX_VALUE
        else -> error("Unexpected private group control")
    }
}

// A window is scoped to an authenticated sender and their current invitation.
// Bounded reordering is allowed. Old packets cannot reappear after pruning,
// clock changes, app restarts or a leave followed by a fresh invitation.
private data class Seen(val high: Long = 0, val bits: Long = 0) {
    fun add(sequence: Long): Seen {
        require(sequence > 0)
        if (sequence > high) {
            val gap = sequence - high
            return Seen(sequence, (if (gap >= 64) 0L else bits shl gap.toInt()) or 1L)
        }
        val distance = high - sequence
        require(distance < 64)
        val bit = 1L shl distance.toInt()
        require((bits and bit) == 0L)
        return copy(bits = bits or bit)
    }
}

private data class Post(
    val id: String, val sender: String, val body: String, val at: Long, val expires: Long,
    val sequence: Long, val confirmed: Boolean = true, val uncertain: Boolean = false,
) {
    override fun toString() = "Post(redacted)"
    fun view() = PrivateRosterMessage(id, sender, JSONObject(body), at, expires, confirmed, uncertain)
    fun pack() = JSONObject().put("id", id).put("sender", sender).put("body", JSONObject(body))
        .put("at", at).put("expires", expires).put("sequence", sequence)
    companion object {
        fun unpack(obj: JSONObject): Post {
            require(obj.length() == 6)
            val at = obj.positive("at")
            val expires = obj.positive("expires")
            require(expires > at && expires - at <= MAX_AGE)
            return Post(obj.identifier("id"), obj.str("sender"), obj.getJSONObject("body").payload(),
                at, expires, obj.positive("sequence"))
        }
    }
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun JSONObject.longMap() = keys().asSequence().associateWith { positive(it) }
private fun Map<String, Long>.json() = JSONObject().also { out -> forEach { (key, value) -> out.put(key, value) } }

private data class Group(
    val id: String, val creator: String, val title: String,
    val status: PrivateRosterStatus = PrivateRosterStatus.Joined,
    val members: Map<String, Long> = mapOf(creator to 1L),
    val pending: Map<String, Long> = emptyMap(), val readOnly: Set<String> = emptySet(),
    val ticket: Long = 1L, val revision: Long = 1L, val serial: Long = 0L,
    val seen: Map<String, Seen> = emptyMap(), val messages: List<Post> = emptyList(),
    val waiting: List<Pair<Long, Post>> = emptyList(),
) {
    override fun toString() = "Group(redacted)"
    fun paused(blocked: Set<String>) = blocked.isNotEmpty() &&
        (creator in blocked || members.keys.any(blocked::contains))
    fun view(blocked: Set<String>): PrivateRoster {
        val paused = paused(blocked)
        val visible = if (paused) emptyList() else messages.filterNot { it.sender in blocked }
        return PrivateRoster(id, creator, title, members.keys.sorted(), pending.keys.sorted(),
            readOnly.toSet(), status, visible.sortedBy { it.at }.map(Post::view), revision, paused)
    }
    fun pack() = JSONObject().put("id", id).put("creator", creator).put("title", title)
        .put("status", status.name).put("members", members.json()).put("pending", pending.json())
        .put("readonly", JSONArray(readOnly.toList())).put("ticket", ticket).put("rev", revision)
        .put("serial", serial).put("seen", JSONObject().also { obj ->
            for ((user, window) in seen) obj.put(user, JSONArray().put(window.high).put(window.bits))
        }).put("messages", JSONArray(messages.map {
            JSONObject().put("post", it.pack()).put("ok", it.confirmed).apply {
                if (it.uncertain) put("uncertain", true)
            }
        }))
        .put("waiting", JSONArray(waiting.map { JSONObject().put("rev", it.first).put("post", it.second.pack()) }))
    companion object {
        fun unpack(obj: JSONObject): Group {
            val flags = obj.getJSONArray("readonly")
            val seen = obj.getJSONObject("seen")
            return Group(obj.identifier("id"), obj.str("creator"), obj.str("title"),
                PrivateRosterStatus.valueOf(obj.str("status")), obj.getJSONObject("members").longMap(),
                obj.getJSONObject("pending").longMap(), List(flags.length()) { flags.getString(it) }.toSet(),
                obj.positive("ticket"), obj.positive("rev"), obj.number("serial"),
                seen.keys().asSequence().associateWith { key ->
                    val pair = seen.getJSONArray(key)
                    Seen(pair.getLong(0), pair.getLong(1))
                }, obj.getJSONArray("messages").objects().map {
                    Post.unpack(it.getJSONObject("post")).copy(confirmed = it.getBoolean("ok"),
                        uncertain = it.optBoolean("uncertain", false))
                }, obj.getJSONArray("waiting").objects().map { it.positive("rev") to Post.unpack(it.getJSONObject("post")) })
        }
    }
}

// Store one post and its exact destination tickets, never 99 copies of it.
// The local delivery ID is independent of the encrypted message ID.
private data class Batch(
    val group: String, val creator: String, val kind: String, val to: Map<String, Long>,
    val post: String = "", val id: String = nonce(),
) {
    override fun toString() = "Batch(redacted)"
    fun pack() = JSONObject().put("group", group).put("creator", creator).put("kind", kind)
        .put("to", to.json()).put("post", post).put("id", id)
    companion object {
        fun unpack(obj: JSONObject) = Batch(obj.identifier("group"), obj.str("creator"), obj.str("kind"),
            obj.getJSONObject("to").longMap(), obj.str("post"), obj.identifier("id"))
    }
}

private class Ledger(
    val groups: MutableMap<String, Group> = linkedMapOf(),
    val retired: MutableMap<String, Long> = mutableMapOf(),
    val queue: MutableList<Batch> = mutableListOf(),
) {
    // Group, Batch, and all nested values are immutable. Changes become visible
    // only after their encrypted snapshot has been committed successfully.
    fun draft() = Ledger(groups.toMutableMap(), retired.toMutableMap(), queue.toMutableList())
    fun encode(owner: String): ByteArray = JSONObject().put("version", 2).put("owner", owner)
        .put("groups", JSONArray(groups.values.map { it.pack() })).put("retired", retired.json())
        .put("queue", JSONArray(queue.map { it.pack() })).toString().encodeToByteArray()
    fun enqueue(group: Group, kind: String, to: Map<String, Long>, post: String = "") {
        if (to.isNotEmpty()) queue.add(Batch(group.id, group.creator, kind, to, post))
    }
    fun forgetDestination(group: Group, peer: String) {
        queue.replaceAll { if (it.group == group.id && it.creator == group.creator && peer in it.to)
            it.copy(to = it.to - peer) else it }
        queue.removeAll { it.to.isEmpty() }
    }
    fun retire(group: Group) {
        groups.remove(group.id)
        queue.removeAll { it.group == group.id && it.creator == group.creator }
        val key = group.creator + "/" + group.id
        retired[key] = maxOf(retired[key] ?: 0L, group.ticket)
    }
    fun prune(now: Long): Boolean {
        var changed = false
        for ((id, group) in groups.entries) {
            val expired = group.messages.filter { it.expires <= now }.map { it.id }.toSet()
            val waiting = group.waiting.filter { it.second.expires > now }
            if (expired.isEmpty() && waiting.size == group.waiting.size) continue
            changed = true
            groups[id] = group.copy(messages = group.messages.filterNot { it.id in expired }, waiting = waiting)
            queue.removeAll { it.group == id && it.post in expired }
        }
        return changed
    }
    // Retain current enrolment and unsubmitted messages over older history.
    // Never delete tombstones or queued revocations to make room for a post.
    fun trim(force: Boolean = false): Boolean {
        var changed = false
        for ((id, group) in groups.entries) {
            val limit = if (force) group.messages.size * 3 / 4 else MAX_HISTORY
            if (group.messages.size <= limit) continue
            val queued = queue.filter { it.group == id }.map { it.post }.toSet()
            val old = group.messages.dropLast(1).filter { it.id !in queued && (it.confirmed || it.uncertain) }
                .take(group.messages.size - limit)
            if (old.isEmpty()) continue
            groups[id] = group.copy(messages = group.messages - old.toSet())
            changed = true
        }
        return changed
    }
    companion object {
        fun decode(owner: String, input: ByteArray): Ledger {
            require(input.size in 2..MAX_BOOK)
            val obj = JSONObject(input.decodeToString(throwOnInvalidSequence = true))
            check(obj.get("owner") == owner && obj.opt("version") == 2)
            val groups = obj.getJSONArray("groups").objects().map { Group.unpack(it) }
            check(groups.distinctBy { it.id }.size == groups.size)
            return Ledger(groups.associateBy { it.id }.toMutableMap(), obj.getJSONObject("retired").longMap().toMutableMap(),
                obj.getJSONArray("queue").objects().map { Batch.unpack(it) }.toMutableList())
        }
    }
}

/**
 * One instance per signed-in account, owned by MatrixRepository. Incoming
 * sender and destination MUST come from the verified automatic direct session.
 *
 * The creator's phone orders membership changes. Members submit to the
 * creator, who verifies the exact reviewed revision before relaying. Thus an
 * offline sender with a stale list cannot send a new post to a removed phone.
 * The cost is that forwarding waits for the creator to connect. Recipients
 * authenticate the creator, who vouches for a relayed post's author.
 */
internal class PrivateRosterBook private constructor(
    private val owner: String, private val store: MessengerProtectedStore?, private var ledger: Ledger,
) {
    private val server = owner.substringAfter(':')
    private var blocked = emptySet<String>()
    private var failed = false
    init { require(matrixUserId(owner) == owner) }
    override fun toString() = "PrivateRosterBook(redacted)"

    companion object {
        fun open(store: MessengerProtectedStore, owner: String): PrivateRosterBook {
            val data = store.readRoster(owner)
            return try {
                PrivateRosterBook(owner, store, if (data == null) Ledger() else Ledger.decode(owner, data))
            } finally { data?.fill(0) }
        }
        fun memory(owner: String) = PrivateRosterBook(owner, null, Ledger())
    }

    @Synchronized fun close() {
        failed = true
        ledger = Ledger()
    }

    private fun commit(next: Ledger, limit: Int = MAX_BOOK) {
        check(!failed)
        next.trim()
        if (next.groups.values.any { it.messages.size > MAX_HISTORY }) throw PrivateRosterCapacity()
        var raw = next.encode(owner)
        try {
            while (raw.size > limit) {
                if (!next.trim(force = true)) throw PrivateRosterCapacity()
                raw.fill(0)
                raw = next.encode(owner)
            }
            if (store != null) try {
                store.saveRoster(owner, raw)
            } catch (failure: Throwable) {
                close()
                throw failure
            }
            // The JVM fixture has no keystore. Exercise the very same
            // serialized restart path after each transaction in that case.
            ledger = if (store == null) Ledger.decode(owner, raw) else next
        } finally { raw.fill(0) }
    }

    private fun prune(now: Long) {
        check(!failed)
        val next = ledger.draft()
        if (next.prune(now)) commit(next)
    }

    @Synchronized fun groups(now: Long = System.currentTimeMillis()): List<PrivateRoster> {
        prune(now)
        return ledger.groups.values.map { it.view(blocked) }
    }

    // Call on opening the book and whenever the account or local block list
    // changes. The policy itself belongs to the existing safety store. A copy
    // already submitted to the service cannot be recalled. Unsubmitted posts
    // must not quietly resume after an unblock, even across a restart.
    @Synchronized fun applyBlocks(blocked: Set<String>) {
        check(!failed)
        if (this.blocked == blocked) return
        val next = blocked.toSet()
        val draft = ledger.draft()
        var changed = false
        for (before in ledger.groups.values) {
            if (before.creator in next && before.status != PrivateRosterStatus.Joined) {
                draft.retire(before)
                changed = true
                continue
            }
            if (before.creator == owner) for (peer in before.pending.keys.filter(next::contains)) {
                draft.removePeer(draft.groups.getValue(before.id), peer, true)
                changed = true
            }
            val group = draft.groups.getValue(before.id)
            val pause = group.paused(next)
            val authors = group.messages.filter { it.sender in next }.map { it.id }.toSet()
            val cancel = draft.queue.filter { it.group == group.id && it.post.isNotEmpty() &&
                (pause || it.post in authors || it.to.keys.any(next::contains)) }
            val discarded = group.waiting.filter { pause || it.second.sender in next }
            if (!pause && cancel.isEmpty() && discarded.isEmpty()) continue
            val unsent = cancel.filter { it.kind == "post" }.map { it.post }.toSet()
            val remaining = group.messages.filterNot { it.id in unsent }.map {
                if (pause && !it.confirmed) it.copy(uncertain = true) else it
            }
            var seen = group.seen
            for ((_, post) in discarded.sortedBy { it.second.sequence }) {
                val window = seen[group.creator] ?: Seen()
                val marked = runCatching { window.add(post.sequence) }.getOrNull() ?: continue
                seen = seen + (group.creator to marked)
            }
            draft.queue.removeAll(cancel.toSet())
            val updated = group.copy(messages = remaining, seen = seen, waiting = group.waiting - discarded.toSet())
            if (cancel.isNotEmpty() || updated != group) {
                draft.groups[group.id] = updated
                changed = true
            }
        }
        if (changed) commit(draft)
        this.blocked = next
    }

    private fun validPeer(peer: String) = peer != owner && matrixUserId(peer) == peer && peer.substringAfter(':') == server

    private fun checkAudience(people: Collection<String>) {
        require(people.size in 1 until GROUP_MAX_MEMBERS && people.toSet().size == people.size &&
            people.all { it !in blocked && validPeer(it) })
        // Reserve enough room for the complete roster before issuing invites.
        require(memberList(people + owner, emptySet()).toString().encodeToByteArray().size <=
            AUTOMATIC_MAX_CONTENT - 1_200)
    }

    private fun memberList(members: Collection<String>, readOnly: Set<String>) =
        JSONArray(members.sorted().map { (if (it in readOnly) "r" else "w") + it.substringBefore(':') })

    private fun creatorGroup(id: String) = requireNotNull(ledger.groups[id]).also {
        require(it.creator == owner && it.status == PrivateRosterStatus.Joined)
    }

    @Synchronized fun create(title: String, peers: List<String>): String {
        check(!failed)
        val selected = peers.toList()
        val name = requireNotNull(normalizedGroupName(title)).also { require(validPrivateGroupName(it)) }
        checkAudience(selected)
        val group = Group(nonce(), owner, name, pending = selected.associateWith { 2L }, ticket = 2L)
        val draft = ledger.draft()
        draft.groups[group.id] = group
        draft.enqueue(group, "invite", group.pending)
        commit(draft, DATA_BUDGET)
        return group.id
    }

    @Synchronized fun accept(id: String) {
        val group = requireNotNull(ledger.groups[id])
        require(group.status == PrivateRosterStatus.Invited && group.creator != owner && !group.paused(blocked))
        val draft = ledger.draft()
        draft.groups[id] = group.copy(status = PrivateRosterStatus.Joining)
        draft.enqueue(group, "accept", mapOf(group.creator to group.ticket))
        commit(draft)
    }

    @Synchronized fun invite(id: String, peer: String) {
        val group = creatorGroup(id)
        require(peer !in group.members && peer !in group.pending && group.ticket < Long.MAX_VALUE - 1)
        checkAudience((group.members.keys - owner) + group.pending.keys + peer)
        val ticket = group.ticket + 1
        val draft = ledger.draft()
        draft.groups[id] = group.copy(ticket = ticket, pending = group.pending + (peer to ticket))
        draft.enqueue(group, "invite", mapOf(peer to ticket))
        commit(draft)
    }

    @Synchronized fun leave(id: String) {
        val group = requireNotNull(ledger.groups[id])
        val draft = ledger.draft()
        draft.retire(group)
        if (owner == group.creator) draft.enqueue(group, "revoke", (group.members - owner) + group.pending)
        else draft.enqueue(group, "leave", mapOf(group.creator to group.ticket))
        commit(draft)
    }

    private fun Ledger.changeRoster(group: Group) {
        require(group.creator == owner && group.revision < Long.MAX_VALUE - 1)
        val updated = group.copy(revision = group.revision + 1)
        groups[group.id] = updated
        // Coalesce membership announcements, never relays. Send the new state
        // before any remaining message. Do not add newcomers to previous posts.
        val authors = group.messages.associate { it.id to it.sender }
        queue.removeAll {
            it.group == group.id && (it.kind == "state" ||
                it.kind == "relay" && (authors[it.post].orEmpty() !in group.members || authors[it.post].orEmpty() in group.readOnly))
        }
        if (group.members.size > 1)
            queue.add(0, Batch(group.id, owner, "state", group.members - owner))
    }

    private fun Ledger.removePeer(group: Group, peer: String, notify: Boolean) {
        require(group.creator == owner && peer != owner)
        val ticket = requireNotNull(group.members[peer] ?: group.pending[peer])
        forgetDestination(group, peer)
        if (peer in group.members) {
            changeRoster(group.copy(members = group.members - peer, readOnly = group.readOnly - peer,
                seen = group.seen - peer))
        } else groups[group.id] = group.copy(pending = group.pending - peer)
        if (notify) enqueue(group, "revoke", mapOf(peer to ticket))
    }

    @Synchronized fun remove(id: String, peer: String) {
        val draft = ledger.draft()
        draft.removePeer(creatorGroup(id), peer, true)
        commit(draft)
    }

    @Synchronized fun readOnly(id: String, peer: String, value: Boolean) {
        val group = creatorGroup(id)
        require(peer != owner && peer in group.members && !group.paused(blocked))
        if ((peer in group.readOnly) == value) return
        val draft = ledger.draft()
        draft.changeRoster(group.copy(readOnly = if (value) group.readOnly + peer else group.readOnly - peer))
        commit(draft)
    }

    @Synchronized fun post(id: String, content: JSONObject, now: Long, expires: Long) {
        prune(now)
        val group = requireNotNull(ledger.groups[id])
        require(group.status == PrivateRosterStatus.Joined && owner in group.members && !group.paused(blocked) &&
            group.members.size >= 2 && owner !in group.readOnly)
        require(now > 0 && expires > now && expires < Long.MAX_VALUE && expires - now <= MAX_AGE &&
            group.serial < Long.MAX_VALUE - 1)
        val host = owner == group.creator
        require(privatePayloadAllowed(content, server, now))
        val post = Post(nonce(), owner, content.payload(), now, expires, group.serial + 1, host)
        val draft = ledger.draft()
        draft.groups[id] = group.copy(serial = post.sequence, messages = group.messages + post)
        if (host) draft.enqueue(group, "relay", group.members - owner, post.id)
        else draft.enqueue(group, "post", mapOf(group.creator to group.ticket), post.id)
        commit(draft, DATA_BUDGET)
    }

    private fun delivery(batch: Batch, target: String): PrivateDelivery {
        val packet = JSONObject().put("version", 2).put("kind", batch.kind).put("id", batch.group)
            .put("creator", batch.creator).put("from", owner).put("to", target)
            .put("ticket", batch.to.getValue(target))
        val group = ledger.groups[batch.group]
        when (batch.kind) {
            "invite" -> packet.put("title", checkNotNull(group).title)
            "state" -> {
                checkNotNull(group)
                packet.put("revision", group.revision).put("members", memberList(group.members.keys, group.readOnly))
            }
            "post", "relay" -> {
                checkNotNull(group)
                packet.put("revision", group.revision).put("post", group.messages.single { it.id == batch.post }.pack())
            }
            "accept", "leave", "revoke" -> Unit
            else -> error("Unexpected private group control")
        }
        val content = JSONObject().put("msgtype", "m.text").put("body", NOTICE).put(PRIVATE_ROSTER_FIELD, packet)
        check(content.bytes() <= AUTOMATIC_MAX_CONTENT)
        return PrivateDelivery(batch.id + "." + protectedDigest(target), target, content)
    }

    @Synchronized fun outgoing(now: Long = System.currentTimeMillis()): List<PrivateDelivery> {
        prune(now)
        return ledger.queue.flatMap { batch ->
            batch.to.keys.filter { permitted(batch, it) }.map { delivery(batch, it) }
        }
    }

    @Synchronized fun pendingCount(now: Long = System.currentTimeMillis()): Int {
        prune(now)
        if (blocked.isEmpty()) return ledger.queue.sumOf { it.to.size }
        return ledger.queue.sumOf { batch -> batch.to.keys.count { permitted(batch, it) } }
    }

    private fun permitted(batch: Batch, target: String): Boolean {
        if (target in blocked) return false
        if (batch.kind == "leave" || batch.kind == "revoke") return true
        val group = ledger.groups[batch.group] ?: return false
        return !group.paused(blocked)
    }

    // Rendering the entire backlog as 99 JSON copies of every queued post
    // would waste memory. A missing session must not block the other peers.
    @Synchronized fun nextOutgoing(now: Long = System.currentTimeMillis()): List<PrivateDelivery> {
        prune(now)
        val next = linkedMapOf<String, PrivateDelivery>()
        for (batch in ledger.queue) for (target in batch.to.keys) {
            if (target !in next && permitted(batch, target)) next[target] = delivery(batch, target)
        }
        return next.values.toList()
    }

    private fun matching(item: PrivateDelivery): Batch? {
        val id = item.id.substringBefore('.')
        val batch = ledger.queue.singleOrNull { it.id == id && item.peer in it.to } ?: return null
        if (!permitted(batch, item.peer)) return null
        val current = delivery(batch, item.peer)
        return batch.takeIf { current.id == item.id && current.content.toString() == item.content.toString() }
    }

    @Synchronized fun current(delivery: PrivateDelivery, now: Long = System.currentTimeMillis()): Boolean =
        !failed && matching(delivery) != null && runCatching { privateRosterExpiry(delivery.content, now) > now }.getOrDefault(false)

    @Synchronized fun delivered(delivery: PrivateDelivery): Boolean = delivered(listOf(delivery))

    @Synchronized fun delivered(batch: List<PrivateDelivery>): Boolean {
        if (failed || batch.isEmpty()) return false
        val done = batch.mapNotNull { item -> matching(item)?.let { it.id to item.peer } }.groupBy({ it.first }, { it.second })
        if (done.isEmpty()) return false
        val draft = ledger.draft()
        draft.queue.replaceAll { entry -> done[entry.id]?.let { entry.copy(to = entry.to - it.toSet()) } ?: entry }
        draft.queue.removeAll { it.to.isEmpty() }
        commit(draft)
        return true
    }

    // False means malformed, replayed or obsolete. Do not convert a failure
    // into a normal chat message. Persistence errors are deliberately surfaced.
    @Synchronized fun receive(sender: String, content: JSONObject, now: Long): Boolean {
        if (failed || now <= 0 || !validPeer(sender)) return false
        val draft = ledger.draft()
        try {
            draft.prune(now)
            draft.applyPacket(sender, content.envelope(), now)
        } catch (_: Exception) {
            return false
        }
        val kind = content.getJSONObject(PRIVATE_ROSTER_FIELD).getString("kind")
        commit(draft, if (kind == "post" || kind == "relay" || kind == "invite") DATA_BUDGET else MAX_BOOK)
        return true
    }

    private fun Ledger.applyPacket(sender: String, packet: JSONObject, now: Long) {
        val kind = packet.str("kind")
        val expected = when (kind) {
            "invite" -> 8
            "accept", "leave", "revoke" -> 7
            "state", "post", "relay" -> 9
            else -> error("Unknown group command")
        }
        require(packet.length() == expected && packet.str("from") == sender && packet.str("to") == owner)
        require(sender !in blocked || kind in listOf("leave", "revoke", "post", "relay"))
        val id = packet.identifier("id")
        val host = packet.str("creator")
        val ticket = packet.positive("ticket")
        require(ticket > 1)
        val localHost = host == owner
        require(if (kind in listOf("invite", "state", "revoke", "relay")) host == sender else localHost)
        val current = groups[id]
        require(current == null || current.creator == host)
        val key = host + "/" + id
        if (kind == "invite") {
            val title = packet.str("title")
            require(validPrivateGroupName(title) && ticket > (retired[key] ?: 0L) &&
                ticket > (current?.ticket ?: 0L))
            // A newer invitation is never an implicit acceptance, even when
            // a revoke is still in transit or the previous group was joined.
            if (current != null) retire(current)
            groups[id] = Group(id, host, title, PrivateRosterStatus.Invited, ticket = ticket)
            return
        }
        if (kind == "revoke") {
            require(ticket > (retired[key] ?: 0L) && ticket >= (current?.ticket ?: 0L))
            if (current != null) retire(current)
            retired[key] = ticket
            return
        }
        val group = requireNotNull(current)
        require(if (localHost) (group.members[sender] ?: group.pending[sender]) == ticket
            else group.ticket == ticket)
        when (kind) {
            "accept" -> {
                require(group.pending[sender] == ticket && group.members.size < GROUP_MAX_MEMBERS)
                forgetDestination(group, sender)
                changeRoster(group.copy(members = group.members + (sender to ticket), pending = group.pending - sender))
            }
            "leave" -> removePeer(group, sender, false)
            "state" -> installRoster(group, packet)
            "post", "relay" -> {
                val revision = packet.positive("revision")
                val post = Post.unpack(packet.getJSONObject("post"))
                require(post.expires > now && post.at - now <= 300_000L &&
                    privatePayloadAllowed(JSONObject(post.body), server, now))
                if (kind == "post") require(post.sender == sender && sender in group.members &&
                    sender !in group.readOnly && revision == group.revision)
                // Consume the replay position without ever persisting content
                // from a blocked author, including indirect messages via a host.
                if (group.paused(blocked) || sender in blocked || post.sender in blocked) {
                    require(group.status != PrivateRosterStatus.Invited && revision >= group.revision)
                    val marked = (group.seen[sender] ?: Seen()).add(post.sequence)
                    groups[id] = group.copy(seen = group.seen + (sender to marked))
                    return
                }
                if (kind == "relay" && revision > group.revision) {
                    // Independent callbacks can arrive before their state
                    // snapshot. Never display a future revision prematurely.
                    require(group.status != PrivateRosterStatus.Invited && group.waiting.size < 32 &&
                        group.waiting.none { it.second.id == post.id || it.second.sequence == post.sequence })
                    (group.seen[sender] ?: Seen()).add(post.sequence)
                    groups[id] = group.copy(waiting = group.waiting + (revision to post))
                    return
                }
                require(group.status == PrivateRosterStatus.Joined)
                // A host may have acknowledged a submission before a roster
                // change. Only our exact outstanding post can confirm late.
                if (revision != group.revision) require(kind == "relay" && revision < group.revision &&
                    post.sender == owner && group.messages.any { it.id == post.id && it.uncertain })
                if (kind == "post") {
                    require(group.messages.none { it.id == post.id } && group.serial < Long.MAX_VALUE - 1)
                    val window = (group.seen[sender] ?: Seen()).add(post.sequence)
                    // Relays, including the author's confirmation, have a
                    // distinct monotonic sequence assigned by this phone.
                    val forwarded = post.copy(sequence = group.serial + 1)
                    groups[id] = group.copy(serial = forwarded.sequence, seen = group.seen + (sender to window),
                        messages = group.messages + forwarded)
                    enqueue(group, "relay", group.members - owner, forwarded.id)
                } else acceptRelay(group, post)
            }
            else -> error("Unexpected private group command")
        }
    }

    private fun Ledger.acceptRelay(group: Group, post: Post) {
        if (group.paused(blocked) || post.sender in blocked) {
            val window = (group.seen[group.creator] ?: Seen()).add(post.sequence)
            groups[group.id] = group.copy(seen = group.seen + (group.creator to window))
            return
        }
        val previous = group.messages.singleOrNull { it.id == post.id }
        require(post.sender in group.members &&
            (post.sender !in group.readOnly || (post.sender == owner && previous?.uncertain == true)))
        if (previous != null) {
            require(post.sender == owner && !previous.confirmed &&
                previous.copy(sequence = post.sequence, confirmed = true, uncertain = false) == post)
        }
        // Reject unsolicited assertions about our own messages.
        require(post.sender != owner || previous != null)
        val window = (group.seen[group.creator] ?: Seen()).add(post.sequence)
        queue.removeAll { it.group == group.id && it.post == post.id }
        groups[group.id] = group.copy(seen = group.seen + (group.creator to window),
            messages = group.messages.filterNot { it.id == post.id } + post)
    }

    private fun Ledger.installRoster(group: Group, packet: JSONObject) {
        val revision = packet.positive("revision")
        require(group.status != PrivateRosterStatus.Invited && revision > group.revision)
        val list = packet.getJSONArray("members")
        require(list.length() in 2..GROUP_MAX_MEMBERS)
        val roles = linkedMapOf<String, Long>()
        val readOnly = mutableSetOf<String>()
        var previous = ""
        repeat(list.length()) {
            val raw = list.get(it) as String
            require(raw.length >= 3 && raw[0] in "rw" && raw[1] == '@' && ':' !in raw)
            val user = raw.drop(1) + ":" + server
            require(matrixUserId(user) == user && user > previous)
            previous = user
            roles[user] = if (user == owner) group.ticket else 1L
            if (raw[0] == 'r') readOnly.add(user)
        }
        require(owner in roles && group.creator in roles && group.creator !in readOnly)
        // Never retarget a queued post at an audience its author didn't see.
        // A post already submitted to the host may have reached recipients.
        // Retain that row, disallow resubmission, and accept its exact echo.
        val unsent = queue.filter { it.group == group.id && it.kind == "post" }.map { it.post }.toSet()
        queue.removeAll { it.group == group.id && (it.kind == "accept" || it.kind == "post") }
        val retained = group.messages.filterNot { it.id in unsent }.map {
            if (it.confirmed) it else it.copy(uncertain = true)
        }
        groups[group.id] = group.copy(members = roles, readOnly = readOnly, revision = revision,
            status = PrivateRosterStatus.Joined, messages = retained,
            waiting = group.waiting.filter { it.first > revision })
        for ((target, post) in group.waiting.sortedBy { it.second.sequence }) {
            if (target == revision) {
                try { acceptRelay(groups.getValue(group.id), post) }
                catch (_: IllegalArgumentException) { /* A bad relay cannot block an authentic update. */ }
            }
        }
    }
}
