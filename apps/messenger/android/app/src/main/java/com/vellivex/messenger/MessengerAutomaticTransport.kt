// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

private const val CONTROL_FIELD = "com.vellivex.setup.v1"
private const val CONTROL_LIMIT = 41000
internal const val AUTOMATIC_SETUP_REPLY = "com.vellivex.group.setup.v1"

internal fun AutomaticPacket.setupReply(room: String): String {
    require(kind != "data" && room.startsWith('!') && room.length in 2..255)
    return JSONObject().put("room",room).put("setup",JSONObject(content())).toString()
        .also { require(it.encodeToByteArray().size < CONTROL_LIMIT) }
}

internal fun readSetupReply(raw: String, from: String, to: String): Pair<String,AutomaticPacket>? {
    if (raw.length >= CONTROL_LIMIT || raw.encodeToByteArray().size >= CONTROL_LIMIT) return null
    return try {
        val obj = JSONObject(raw)
        val id = obj.get("room") as String
        require(obj.length() == 2 && id.startsWith('!') && id.length in 2..255)
        val packet = requireNotNull(AutomaticPacket.read(obj.getJSONObject("setup")))
        require(packet.kind != "data" && packet.sender == from && packet.recipient == to)
        id to packet
    } catch (_: Exception) { null }
}

internal fun JSONObject.automaticEnvelope() = has(AUTOMATIC_FIELD) || has(CONTROL_FIELD) ||
    has(AUTOMATIC_GROUP_FIELD) || has(AUTOMATIC_NOTE_FIELD) || opt("body") == AUTOMATIC_NOTICE

internal fun MessengerRoom.automaticPeers(owner: String): Set<String> {
    require(encrypted && peerVerified && membership == MessengerMembership.Joined &&
        !contactKeyChanged && !contactComparison.requiresCheck)
    if (selfNotes) return emptySet()
    if (!isGroup) return setOf(requireNotNull(peerId).also { require(it != owner) })
    require(canReadHistory && members.size in 2..100 && members.all { it.verified })
    val joined = members.filter { it.membership == MessengerMembership.Joined }
    require(joined.size >= 2 && joined.map { it.membershipEvent }.all { it?.startsWith('$') == true })
    val ids = joined.map { it.userId }.toSet()
    require(owner in ids && ids.size == joined.size)
    return ids - owner
}

// An offer goes only to its addressed device. Combining setup packets reduces
// Matrix traffic when one sender starts a conversation with many group members.
internal fun automaticBatches(packets: List<AutomaticPacket>): List<Pair<String,List<AutomaticPacket>>> {
    require(packets.size <= 99 && packets.none { it.kind == "data" } &&
        packets.map { it.recipient }.distinct().size == packets.size && packets.map { it.sender }.distinct().size <= 1)
    val answer = mutableListOf<Pair<String,List<AutomaticPacket>>>()
    val part = mutableListOf<AutomaticPacket>()
    fun encode(list: List<AutomaticPacket>) = if (list.size == 1) list.single().content() else
        JSONObject().put("msgtype","m.text").put("body",AUTOMATIC_NOTICE)
            .put(CONTROL_FIELD,JSONArray(list.map { JSONObject(it.content()) })).toString()
    fun flush() {
        if (part.isEmpty()) return
        val content = encode(part)
        require(content.encodeToByteArray().size < CONTROL_LIMIT)
        answer.add(content to part.toList())
        part.clear()
    }
    for (packet in packets) {
        if (part.size >= 12 || encode(part + packet).encodeToByteArray().size >= CONTROL_LIMIT) flush()
        part.add(packet)
    }
    flush()
    return answer
}

internal fun automaticTarget(content: JSONObject, owner: String, sender: String): AutomaticPacket? {
    if (content.has(CONTROL_FIELD)) {
        val list = content.optJSONArray(CONTROL_FIELD) ?: return null
        if (content.length() != 3 || content.opt("msgtype") != "m.text" || content.opt("body") != AUTOMATIC_NOTICE ||
            list.length() !in 2..12 || sender == owner || content.toString().encodeToByteArray().size >= CONTROL_LIMIT) return null
        val peers = mutableSetOf<String>()
        var result: AutomaticPacket? = null
        for (i in 0 until list.length()) {
            val packet = AutomaticPacket.read(list.optJSONObject(i) ?: return null) ?: return null
            if (packet.sender != sender || packet.kind == "data" || !peers.add(packet.recipient)) return null
            if (packet.recipient == owner) result = packet
        }
        return result
    }
    return AutomaticPacket.read(content)?.takeIf { it.sender == sender && (it.recipient == owner || sender == owner) }
}

internal fun automaticExpiry(content: JSONObject, now: Long): Long {
    if (content.has(PRIVATE_ROSTER_FIELD)) return privateRosterExpiry(content,now)
    if (!content.has(EXPIRY_FIELD)) return Long.MAX_VALUE
    val value = content.getJSONObject(EXPIRY_FIELD).get("duration_ms")
    require(value is Int || value is Long)
    val duration = (value as Number).toLong()
    require(ChatExpiry.fromMillis(duration) != null && now > 0 && now <= Long.MAX_VALUE - duration)
    return now + duration
}

internal class AutomaticChannels(val owner: String, val room: String) {
    private val sessions = linkedMapOf<String, AutomaticConversation>()
    private val stores = mutableMapOf<String, MessengerProtectedStore>()
    private var failed = false
    private var notes: AutomaticNotes? = null
    @Volatile var checked: MessengerRoom? = null
    @Volatile var nextCheck = 0L
    @Volatile var snapshotPending = true
    @Volatile var privateEpoch = Any()
    @Volatile var privateComplete: Any? = null
    val privateReading = java.util.concurrent.atomic.AtomicBoolean(false)

    fun resumeSnapshots() {
        privateEpoch = Any()
        nextCheck = 0L
        snapshotPending = true
    }
    val work = java.util.concurrent.atomic.AtomicBoolean(false)

    @Synchronized fun close() {
        failed = true
        sessions.clear()
        stores.clear()
        notes?.close()
        notes = null
        checked = null
    }

    @Synchronized fun bindNotes(identity: AutomaticNoteIdentity, storage: MessengerProtectedStore) {
        check(!failed && sessions.isEmpty())
        notes?.close()
        notes = storage.readNotes(identity) ?: AutomaticNotes.start(identity).also(storage::saveNotes)
    }

    @Synchronized fun bind(pairs: Map<String,ProtectedPair>, store: (String) -> MessengerProtectedStore) {
        check(!failed && notes == null)
        for ((peer,pair) in pairs) {
            check(pair.owner == owner && pair.room == room && pair.peer == peer)
            val old = sessions[peer]
            if (old != null) {
                check(old.pair.tag == pair.tag)
                continue
            }
            val disk = store(automaticStoreRoom(room,peer))
            val conversation = disk.readAutomatic(pair) ?: AutomaticConversation.start(pair)
            // A prior process may have died after posting. Keep the ratchet
            // advanced but never send its pending content as a later message.
            conversation.abandonData(System.currentTimeMillis())
            if (conversation.changed) disk.saveAutomatic(conversation)
            stores[peer] = disk
            sessions[peer] = conversation
        }
    }

    @Synchronized fun has(peer: String) = !failed && sessions.containsKey(peer)
    @Synchronized fun ready(peers: Set<String>) = !failed && if (peers.isEmpty()) notes != null
        else peers.all { sessions[it]?.ready == true }

    // One writer per room. No suspend point or network access while holding
    // this lock. Background decryption can proceed while a send waits for setup.
    @Synchronized fun <T> change(block: (Map<String,AutomaticConversation>) -> T): T {
        check(!failed)
        try { return block(sessions) }
        finally {
            try {
                for ((peer,session) in sessions) if (session.changed) stores.getValue(peer).saveAutomatic(session)
            } catch (e: Throwable) { close(); throw e }
        }
    }

    @Synchronized fun note(body: JSONObject, now: Long) =
        checkNotNull(notes).seal(body, now, automaticExpiry(body,now)).toString()

    @Synchronized fun readNote(body: JSONObject, now: Long) = notes?.open(body, now)

    fun controls(peers: Set<String>, now: Long, repliesOnly: Boolean = false): List<AutomaticPacket> = change { all ->
        peers.sorted().mapNotNull { peer ->
            all[peer]?.takeIf { !repliesOnly || it.hasPeerOffer }?.next(now)?.takeIf { it.kind != "data" && it.kind != "mailbox" }
        }
    }

    fun sent(packets: List<AutomaticPacket>) = change { all ->
        packets.forEach { all.getValue(it.recipient).delivered(it) }
    }

    fun release(packets: List<AutomaticPacket>) = change { all ->
        packets.forEach { all.getValue(it.recipient).abandonData(System.currentTimeMillis()) }
    }

    fun receive(event: AutomaticEvent, device: String?, current: Boolean = true): JSONObject? = change { all ->
        val peer = if (event.own) event.packet.recipient else event.packet.sender
        val session = all[peer] ?: return@change null
        if (device != null && device != (if (event.own) session.pair.mine else session.pair.other)) return@change null
        val now = System.currentTimeMillis()
        if (current) session.ingest(listOf(event),now)
        session.clear(event,now)
    }


    // The repository refreshes membership, keys, block and timer policy before
    // each network operation. Keep the bound audience and ratchet under one lock.
    private fun <T> sealedChannel(action: (SealedChannel) -> T): T = change { all ->
        val info = checkNotNull(checked)
        check(info.id == room && !info.selfNotes)
        action(SealedChannel(info, owner, all))
    }

    private fun <T> manual(peer: String, action: (AutomaticConversation) -> T): T = sealedChannel {
        check(it.roster.isEmpty())
        action(it.session(peer))
    }

    fun sealedStatus(peer: String) = sealedChannel { it.box(peer).status(it.roster) }
    fun sealedProvision(peer: String) = sealedChannel { it.box(peer).provision() }
    fun sealedIntroduction(peer: String, now: Long, checkpoint: String) =
        manual(peer) { it.sealedIntroduction(now, checkpoint) }
    fun sealedSetup(peer: String, now: Long, checkpoint: String) =
        sealedChannel { it.session(peer).sealedSetup(now, checkpoint, it.roster) }

    fun sealedRevoke(peer: String) = sealedChannel { it.box(peer).revoke() }
    fun sealedRevoked(peer: String) = sealedChannel { it.box(peer).revoked() }
    fun sealedPoll(peer: String) = sealedChannel { it.box(peer).poll(it.roster) }

    fun sealedReceive(peer: String, response: JSONObject, now: Long, request: JSONObject,
        verifyCheckpoint: (String) -> Unit = {}) = sealedChannel {
        it.box(peer).receiveChecked(response, now, request, it.roster, verifyCheckpoint)
    }

    fun sealedSend(peer: String, content: JSONObject, now: Long, checkpoint: String) = manual(peer) {
        check(!it.pending)
        it.sealedMailbox().send(content, now, checkpoint)
    }
    fun sealedPending(peer: String, now: Long) = manual(peer) { it.sealedMailbox().pending(now) }
    fun sealedCanSend(peer: String, mail: SealedMail, now: Long) =
        sealedChannel { it.canSend(peer, mail, now) }
    fun sealedSent(peer: String, id: String, now: Long) = sealedChannel { it.box(peer).sent(id, now) }
    fun sealedDiscard(peer: String, id: String) = sealedChannel { it.box(peer).discard(id) }

    fun sealedLines(peer: String, now: Long) = manual(peer) { it.sealedMailbox().lines(now) }
    fun sealedFilter(peer: String, now: Long, keep: (SealedLine) -> Boolean) =
        manual(peer) { it.sealedMailbox().filter(now, keep = keep) }

    fun sealedPrepare(content: JSONObject, now: Long, checkpoint: String, reference: String? = null) =
        sealedChannel { it.prepare(content, now, checkpoint, reference ?: newSealedReference()) }
    fun sealedPendingPayload(peer: String, now: Long) = sealedChannel { it.box(peer).pendingPayload(now) }
    fun sealedPendingAll(now: Long) = sealedChannel { it.pending(now) }
    fun sealedMatching(content: JSONObject, now: Long, reference: String? = null) =
        sealedChannel { it.matches(content, now, reference) }
    fun sealedRows(now: Long) = sealedChannel { it.rows(now) }
    fun sealedPrune(now: Long, keep: (SealedRow) -> Boolean) = sealedChannel { it.prune(now, keep) }
}
