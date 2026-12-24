// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore

internal const val AUTOMATIC_FIELD = "com.vellivex.automatic.v1"
internal const val AUTOMATIC_NOTICE = "Encrypted message · open in the latest Vellivex Messenger"
internal const val AUTOMATIC_MAX_CONTENT = 24_576
private const val WIRE_LIMIT = 42_000
private const val STATE_LIMIT = 950_000
private const val RETRY_AFTER = 60_000L
private const val MODE = "Vellivex automatic 1"

private fun ByteArray.encoded() = Base64.getEncoder().encodeToString(this)
private fun String.binary(max: Int): ByteArray {
    require(length in 1..max)
    return Base64.getDecoder().decode(this).also { require(it.encoded() == this) }
}
private fun JSONObject.text(key: String) = get(key) as String
private fun JSONObject.bytes(key: String, limit: Int = WIRE_LIMIT) = text(key).binary(limit)
private fun JSONObject.number(key: String) = when (val n = get(key)) {
    is Int -> n.toLong()
    is Long -> n
    else -> error("Invalid integer")
}
private fun json(bytes: ByteArray) = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))

// Index by stable account and room, never by current keys. Changing the directory
// result must fail opening the pinned record, not silently start another session.
internal fun automaticStoreRoom(room: String, peer: String) =
    "automatic/" + protectedDigest(JSONArray(listOf(MODE, room, peer)).toString())

// Offers cannot be transplanted from a manually paired room or another group.
// The outer recipient is a routing hint. The payload also binds both endpoints,
// their exact device/identity revisions, the room and the transport.
private fun ProtectedPair.automaticBinding() = ProtectedPair(owner, peer, room, mine, other,
    protectedDigest(JSONArray(listOf(MODE, room, tag)).toString()))

internal class AutomaticPacket internal constructor(
    val kind: String, val sender: String, val recipient: String, val tag: String,
    internal val data: String,
) {
    init {
        require(kind in setOf("offer","start","ack","mailbox","data"))
        require(sender != recipient && sender.length in 1..256 && recipient.length in 1..256 &&
            matrixUserId(sender) == sender && matrixUserId(recipient) == recipient)
        require(tag.length == 44 && tag.binary(44).size == 32)
        data.binary(if (kind == "offer") 8192 else WIRE_LIMIT)
    }
    val reference = protectedDigest(JSONArray(listOf(MODE, kind, sender, recipient, tag, data)).toString())
    fun content(): String = JSONObject().put("msgtype","m.text").put("body",AUTOMATIC_NOTICE)
        .put(AUTOMATIC_FIELD,JSONObject().put("kind",kind).put("sender",sender)
            .put("recipient",recipient).put("tag",tag).put("data",data))
        .toString().also { require(it.encodeToByteArray().size < 45_000) }
    override fun toString() = "AutomaticPacket(private)"

    companion object {
        fun read(content: JSONObject): AutomaticPacket? {
            if (content.opt("msgtype") != "m.text" || content.opt("body") != AUTOMATIC_NOTICE ||
                content.length() != 3) return null
            val obj = content.optJSONObject(AUTOMATIC_FIELD) ?: return null
            if (obj.length() != 5) return null
            return try {
                AutomaticPacket(obj.text("kind"),obj.text("sender"),obj.text("recipient"),
                    obj.text("tag"),obj.text("data"))
            } catch (_: Exception) { null }
        }
    }
}

internal class AutomaticEvent(val packet: AutomaticPacket, val id: String, val time: Long,
    val expiry: Long, val own: Boolean, val toDevice: Boolean = false) {
    var authenticatedExpiry: Long? = null
        private set
    private var proof: String? = null

    internal fun authenticated(room: String, content: JSONObject, expires: Long) {
        authenticatedExpiry = expires
        proof = protectedDigest(room + "\n" + content.toString())
    }

    internal fun matches(room: String, content: JSONObject) =
        authenticatedExpiry == Long.MAX_VALUE && proof == protectedDigest(room + "\n" + content.toString())

    override fun toString() = "AutomaticEvent(private)"
}

/**
 * Only use with a freshly verified Matrix pair and authenticated SDK events from
 * this room. Never accept the sender or ownership assertion from packet JSON.
 * Repository operations are serialized. Save changes before submitting packets
 * and after delivery. An interrupted send reuses the original sealed bytes.
 */
internal class PendingRosterEvent(val id: String, val at: Long, val content: JSONObject) {
    override fun toString() = "PendingRosterEvent(redacted)"
}

// Called only on the authenticated, local receipt cache for this exact pair.
// No outbound, to-device, expired, unanchored, or ordinary chat content.
internal fun incomingRosterReceipts(cache: JSONObject, now: Long): List<PendingRosterEvent> =
    cache.keys().asSequence().mapNotNull { ref ->
        val entry = cache.optJSONObject(ref) ?: return@mapNotNull null
        if (now <= 0 || entry.opt("own") != false || entry.opt("device") != false ||
            entry.optLong("expires",0) <= now) return@mapNotNull null
        val event = entry.opt("event") as? String ?: return@mapNotNull null
        val at = entry.optLong("at",0)
        val body = entry.optJSONObject("content") ?: return@mapNotNull null
        if (!event.startsWith('$') || event.length !in 2..512 || at <= 0 ||
            body.optJSONObject(PRIVATE_ROSTER_FIELD) == null) return@mapNotNull null
        PendingRosterEvent(event,at,JSONObject(body.toString()))
    }.sortedBy { it.at }.take(512).toList()

internal class AutomaticConversation private constructor(
    val pair: ProtectedPair,
    private val row: JSONObject,
) {
    private val bound = pair.automaticBinding()
    private val local get() = ProtectedOffer(row.text("local"),bound,pair.owner)
    private val remote get() = ProtectedOffer(row.text("remote"),bound,pair.peer)
    private val cache get() = row.getJSONObject("cache")
    private val known get() = row.has("remote")
    val hasPeerOffer get() = known
    private val session get() = row.has("session")
    val ready get() = row.opt("active") == true
    val pending get() = row.has("pending")
    var changed = false
        private set
    var incomplete = false
        private set

    init {
        require(row.opt("version") == 2 && row.opt("tag") == bound.tag &&
            row.opt("user") == pair.owner && row.opt("peer") == pair.peer &&
            row.opt("mine") == pair.mine && row.opt("other") == pair.other)
        require(!ready || session)
        require(session != row.has("prekeys") && (!session || known))
    }

    override fun toString() = "AutomaticConversation(private)"
    fun persisted() { changed = false }
    fun save(): ByteArray {
        val data = row.toString().encodeToByteArray()
        if (data.size <= STATE_LIMIT) return data
        val over = data.size - STATE_LIMIT
        data.fill(0)
        // Out-of-order delivery can temporarily enlarge the serialized ratchet.
        // Bound cached history, never the active ratchet or either pending send.
        check(row.has(SEALED_STORE))
        val budget = cache.toString().encodeToByteArray().size - over - 1024
        val keep = pendingPacket()?.reference
        for (key in cache.keys().asSequence().filter { it != keep }
            .sortedBy { k -> cache.getJSONObject(k).let { it.optLong("at", it.optLong("queued")) } }.toList()) {
            cache.remove(key)
            if (cache.toString().encodeToByteArray().size <= budget) break
        }
        return row.toString().encodeToByteArray().also { require(it.size <= STATE_LIMIT) }
    }

    internal fun sealedMailbox(): SealedMailbox {
        check(ready && session && known)
        return SealedMailbox(pair, row, local, remote, ::keys, ::commit) { changed = true }
    }

    internal fun sealedIntroduction(now: Long, checkpoint: String): AutomaticPacket {
        require(now > 0)
        trim(now)
        check(!pending)
        val mailbox = sealedMailbox()
        // Setup lives only inside the pre-existing encrypted direct channel.
        // Neither participant caches this as ordinary renderable message content.
        val packet = encrypt("data", mailbox.introduction(checkpoint))
        mailbox.introducing(packet.reference)
        return queue(packet, now)
    }

    // A distinct encrypted setup kind is a capability advertisement. Older
    // peers cannot accidentally enable automatic delivery by sharing a manual
    // text mailbox. Neither setup kind creates a chat receipt.
    internal fun sealedSetup(now: Long, checkpoint: String, roster: String): AutomaticPacket {
        require(now > 0)
        trim(now)
        check(!pending)
        val mailbox = sealedMailbox()
        check(!mailbox.status(roster).automaticLocal)
        val packet = encrypt("mailbox", mailbox.introduction(checkpoint, roster))
        mailbox.introducing(packet.reference, roster)
        return queue(packet, now)
    }

    private fun keys(): InMemorySignalProtocolStore {
        val localKey = local
        val remoteKey = remote
        val raw = row.bytes("secret")
        val secret = try { IdentityKeyPair(raw) } finally { raw.fill(0) }
        require(secret.publicKey == localKey.key && secret.publicKey != remoteKey.key)
        val store = InMemorySignalProtocolStore(secret,localKey.registration)
        store.saveIdentity(remoteKey.address,remoteKey.key)
        if (session) {
            val data = row.bytes("session",320_000)
            try { store.storeSession(remoteKey.address,SessionRecord(data)) } finally { data.fill(0) }
        } else {
            val pre = row.getJSONObject("prekeys")
            store.storePreKey(1,PreKeyRecord(pre.bytes("once")))
            store.storeSignedPreKey(2,SignedPreKeyRecord(pre.bytes("signed")))
            store.storeKyberPreKey(3,KyberPreKeyRecord(pre.bytes("kyber")))
        }
        return store
    }

    private fun commit(store: InMemorySignalProtocolStore) {
        val peer = remote
        check(store.getIdentity(peer.address) == peer.key && store.containsSession(peer.address))
        val data = store.loadSession(peer.address).serialize()
        try { row.put("session",data.encoded().also { require(it.length <= 320_000) }) }
        finally { data.fill(0) }
        row.remove("prekeys")
        changed = true
    }

    private fun localPacket(kind: String, data: String) =
        AutomaticPacket(kind,pair.owner,pair.peer,pair.tag,data)

    private fun pendingPacket() = row.optJSONObject("pending")?.let {
        localPacket(it.text("kind"),it.text("data"))
    }

    private fun queue(packet: AutomaticPacket, now: Long, expires: Long = Long.MAX_VALUE,
        toDevice: Boolean = false): AutomaticPacket {
        check(!pending && now > 0 && expires > now)
        row.put("pending",JSONObject().put("kind",packet.kind).put("data",packet.data)
            .put("at",now).put("expires",expires).put("device",toDevice))
        changed = true
        return packet
    }

    fun delivered(packet: AutomaticPacket) {
        if (packet.reference != pendingPacket()?.reference) return
        val sent = row.getJSONObject("pending")
        if (packet.kind in setOf("data","mailbox") && row.optJSONObject(SEALED_STORE)?.opt("introducing") == packet.reference)
            sealedMailbox().posted(packet.reference)
        when (packet.kind) {
            "offer" -> row.put("offered",sent.number("at"))
            "start" -> row.put("started",sent.number("at"))
            "ack" -> row.put("active",true).put("acknowledged",sent.number("at"))
        }
        row.remove("pending")
        changed = true
    }

    // A failed multi-recipient build never published this key wrap. Drop its
    // receipt too, while leaving the ratchet advanced.
    fun abandon(packet: AutomaticPacket) {
        if (packet.kind != "data" || pendingPacket()?.reference != packet.reference) return
        row.remove("pending")
        cache.remove(packet.reference)
        changed = true
    }

    // The SDK may have submitted the event before losing its response. Preserve
    // our receipt for the original echo, and never resend it on the next write.
    fun abandonData(now: Long) {
        require(now > 0)
        trim(now)
        if (pendingPacket()?.kind in setOf("data","mailbox")) {
            row.remove("pending")
            changed = true
        }
    }

    private fun encrypt(kind: String, content: JSONObject? = null, expires: Long = Long.MAX_VALUE,
        toDevice: Boolean = false): AutomaticPacket {
        val store = keys()
        val here = local.address
        val there = remote.address
        if (kind == "start") {
            check(!session && pair.initiator)
            SessionBuilder(store,there,here).process(remote.bundle())
        } else check(session)
        val message = JSONObject().put("mode",MODE).put("room",pair.room)
            .put("sender",pair.owner).put("target",pair.peer).put("tag",bound.tag)
            .put("mine",protectedDigest(row.text("local"))).put("other",protectedDigest(row.text("remote")))
            .put("kind",kind).put("expires",expires).put("device",toDevice).put("content",content)
        val clear = if ((kind == "data" || kind == "mailbox") && !toDevice) paddedMessageBytes(message.toString())
            else message.toString().encodeToByteArray()
        val raw = try { SessionCipher(store,here,there).encrypt(clear) } finally { clear.fill(0) }
        check(raw.type == if (kind == "start") CiphertextMessage.PREKEY_TYPE else CiphertextMessage.WHISPER_TYPE)
        val ciphertext = raw.serialize().encoded()
        // The original offer may have scrolled out of the sync window before
        // the recipient connected. A retry must be self-contained.
        val wire = if (kind == "start") JSONObject().put("offer",row.text("local"))
            .put("message",ciphertext).toString().encodeToByteArray().encoded() else ciphertext
        val packet = localPacket(kind,wire)
        packet.content() // Ensure it fits before advancing the persisted state.
        commit(store)
        return packet
    }

    private fun decrypt(event: AutomaticEvent, start: ByteArray? = null): Pair<InMemorySignalProtocolStore,JSONObject> {
        val packet = event.packet
        val store = keys()
        val cipher = SessionCipher(store,local.address,remote.address)
        val clear = if (packet.kind == "start") cipher.decrypt(PreKeySignalMessage(checkNotNull(start)))
            else cipher.decrypt(SignalMessage(packet.data.binary(WIRE_LIMIT)))
        val msg = try { json(clear) } finally { clear.fill(0) }
        check(msg.opt("mode") == MODE && msg.opt("room") == pair.room &&
            msg.opt("sender") == pair.peer && msg.opt("target") == pair.owner && msg.opt("tag") == bound.tag &&
            msg.opt("kind") == packet.kind && msg.opt("device") == event.toDevice &&
            msg.opt("mine") == protectedDigest(row.text("remote")) &&
            msg.opt("other") == protectedDigest(row.text("local")))
        return store to msg
    }

    private fun trim(now: Long) {
        val expired = cache.keys().asSequence().filter { cache.getJSONObject(it).number("expires") <= now }.toList()
        expired.forEach { cache.remove(it); changed = true }
        if ((row.optJSONObject("pending")?.number("expires") ?: Long.MAX_VALUE) <= now) {
            row.remove("pending")
            changed = true
        }
    }

    private fun remember(packet: AutomaticPacket, content: JSONObject, expires: Long, own: Boolean,
        anchor: String?, toDevice: Boolean, time: Long) {
        require(!cache.has(packet.reference))
        val entry = JSONObject().put("own",own).put("expires",expires).put("device",toDevice)
            .put("content",content)
        if (anchor != null) entry.put("event",anchor).put("at",time)
        else entry.put("queued",time)
        cache.put(packet.reference,entry)
        val keep = pendingPacket()?.reference
        while (cache.length() > 512 || cache.toString().encodeToByteArray().size > 500_000) {
            // JSONObject iteration order differs between Android and host
            // implementations, and can change after reopening a record.
            val discard = cache.keys().asSequence().filter { it != packet.reference && it != keep }
                .minBy { key -> cache.getJSONObject(key).let { it.optLong("at",it.optLong("queued")) } }
            cache.remove(discard)
        }
        changed = true
    }

    fun seal(content: JSONObject, now: Long, expires: Long, toDevice: Boolean = false): AutomaticPacket {
        require(now > 0 && expires > now && !content.has(SEALED_CONTROL))
        trim(now)
        check(ready && !pending)
        val data = content.toString().encodeToByteArray()
        val body = try {
            require(data.size in 2..AUTOMATIC_MAX_CONTENT)
            json(data)
        } finally { data.fill(0) }
        val packet = encrypt("data",body,expires,toDevice)
        if (!toDevice) remember(packet,body,expires,true,null,false,now)
        return queue(packet,now,expires,toDevice)
    }

    // An offer or a response carried by the earlier Matrix session may no
    // longer be eligible after comparison. Retry only setup bytes. A message
    // that might already have reached the homeserver is never resubmitted.
    fun afterVerification() {
        if (pending) return
        when {
            ready && !pair.initiator && row.has("acknowledged") -> row.put("acknowledged",0L)
            ready -> return
            pair.initiator && session && row.has("start") -> row.put("started",0L)
            !session -> row.remove("offered")
            else -> return
        }
        changed = true
    }

    // A stable tie-breaker prevents two first sends from creating competing
    // sessions. Restarting replays the original offer and libsignal messages.
    fun next(now: Long): AutomaticPacket? {
        require(now > 0)
        trim(now)
        pendingPacket()?.let { return it.takeUnless { row.getJSONObject("pending").opt("device") == true } }
        if (ready) {
            if (!pair.initiator && row.opt("repeatAck") == true &&
                now - row.number("acknowledged") >= RETRY_AFTER) {
                row.remove("repeatAck")
                return queue(localPacket("ack",row.text("ack")),now)
            }
            return null
        }
        if (!row.has("offered")) return queue(localPacket("offer",row.text("local")),now)
        if (known && pair.initiator && !session) {
            val start = encrypt("start")
            row.put("start",start.data)
            return queue(start,now)
        }
        if (known && !pair.initiator && session) {
            val ack = encrypt("ack")
            row.put("ack",ack.data)
            return queue(ack,now)
        }
        if (pair.initiator && session && now - row.number("started") >= RETRY_AFTER) {
            return queue(localPacket("start",row.text("start")),now)
        }
        if (!session && now - row.number("offered") >= RETRY_AFTER)
            return queue(localPacket("offer",row.text("local")),now)
        return null
    }

    fun pendingDevice(now: Long): AutomaticPacket? {
        require(now > 0)
        trim(now)
        return pendingPacket()?.takeIf { row.getJSONObject("pending").opt("device") == true }
    }

    // Consume a conference key on the pair's ratchet without retaining its
    // plaintext or projecting it into the chat cache. Persist changes before use.
    fun receiveDevice(event: AutomaticEvent, now: Long): JSONObject? {
        if (!ready || now <= 0 || !event.toDevice || event.own || !eligible(event) ||
            event.expiry <= now) return null
        return try {
            val (store,msg) = decrypt(event)
            val content = msg.getJSONObject("content")
            require(content.toString().encodeToByteArray().size <= AUTOMATIC_MAX_CONTENT)
            val expires = msg.number("expires")
            commit(store)
            content.takeIf { expires > now }
        } catch (_: DuplicateMessageException) { null }
        catch (_: Exception) { incomplete = true; null }
    }

    private fun eligible(event: AutomaticEvent): Boolean {
        val packet = event.packet
        if (event.id.length !in 1..512 || event.time <= 0 || packet.tag != pair.tag ||
            (event.toDevice && packet.kind != "data") || (!event.toDevice && !event.id.startsWith('$'))) return false
        return if (event.own) packet.sender == pair.owner && packet.recipient == pair.peer
            else packet.sender == pair.peer && packet.recipient == pair.owner
    }

    private fun acceptOffer(data: String) {
        if (known) {
            check(row.text("remote") == data)
            return
        }
        val offer = ProtectedOffer(data,bound,pair.peer)
        offer.bundle()
        check(offer.key != local.key)
        row.put("remote",data)
        changed = true
    }

    private fun receive(e: AutomaticEvent, now: Long) {
        val packet = e.packet
        if (e.own) {
            if (row.optJSONObject("pending")?.opt("device") == e.toDevice) delivered(packet)
            return
        }
        when (packet.kind) {
            "offer" -> acceptOffer(packet.data)
            "start" -> {
                if (pair.initiator) return
                if (session) {
                    check(row.opt("receivedStart") == packet.reference)
                    if (e.time > row.number("lastStartAt")) {
                        if (ready) row.put("repeatAck",true)
                        row.put("lastStartAt",e.time)
                        changed = true
                    }
                    return
                }
                val initial = json(packet.data.binary(WIRE_LIMIT))
                require(initial.length() == 2)
                val pinned = known
                acceptOffer(initial.text("offer"))
                try {
                    val (store,_) = decrypt(e,initial.bytes("message"))
                    check(!store.containsPreKey(1) && store.hasKyberPreKeyBeenUsed(3))
                    commit(store)
                } catch (error: Exception) {
                    if (!pinned) row.remove("remote")
                    throw error
                }
                row.put("receivedStart",packet.reference).put("lastStartAt",e.time)
                pendingPacket()?.takeIf { it.kind == "offer" }?.let(::delivered)
            }
            "ack" -> {
                if (!pair.initiator || !session || ready) return
                val (store,_) = decrypt(e)
                commit(store)
                pendingPacket()?.takeIf { it.kind == "start" }?.let(::delivered)
                row.put("active",true)
            }
            "mailbox" -> {
                if (!ready || e.toDevice || e.expiry != Long.MAX_VALUE) return
                val (store,msg) = decrypt(e)
                val body = msg.getJSONObject("content")
                require(msg.number("expires") == Long.MAX_VALUE && body.has(SEALED_CONTROL) &&
                    body.toString().encodeToByteArray().size <= AUTOMATIC_MAX_CONTENT)
                commit(store)
                sealedMailbox().offered(body, automatic = true)
            }
            "data" -> {
                if (!ready || cache.has(packet.reference)) return
                val (store,msg) = decrypt(e)
                val body = msg.getJSONObject("content")
                require(body.toString().encodeToByteArray().size <= AUTOMATIC_MAX_CONTENT)
                val expires = minOf(e.expiry,msg.number("expires"))
                commit(store)
                if (expires > now && body.has(SEALED_CONTROL)) {
                    require(!e.toDevice && expires == Long.MAX_VALUE)
                    sealedMailbox().offered(body)
                } else if (expires > now) remember(packet,body,expires,false,e.id,e.toDevice,e.time)
            }
        }
    }

    // Device-addressed responses carry only the same setup protocol as the
    // room. Never accept a content packet here or give a control a timeline ID.
    fun acceptSetupReply(packet: AutomaticPacket, user: String, device: String, now: Long): Boolean {
        if (now <= 0L || packet.kind !in setOf("offer","start","ack","mailbox") ||
            user != pair.peer || device != pair.other || packet.sender != user ||
            packet.recipient != pair.owner || packet.tag != pair.tag) return false
        trim(now)
        receive(AutomaticEvent(packet,packet.reference,now,Long.MAX_VALUE,false),now)
        return true
    }

    fun ingest(events: List<AutomaticEvent>, now: Long) {
        require(now > 0 && events.size <= 1024)
        trim(now)
        val accepted = events.filter { !it.toDevice && eligible(it) && it.expiry > now }.sortedBy { it.time }
        // Never replace a peer offer just because another request arrived.
        for (e in accepted.filter { it.packet.kind == "offer" }) receive(e,now)
        for (e in accepted.filter { it.packet.kind != "offer" }
            .sortedBy { it.packet.kind == "data" || it.packet.kind == "mailbox" }) {
            try { receive(e,now) }
            catch (_: DuplicateMessageException) { /* Already consumed and no longer cached. */ }
            catch (_: Exception) { incomplete = true }
        }
    }

    fun clear(event: AutomaticEvent, now: Long): JSONObject? {
        if (now <= 0 || !eligible(event) || event.packet.kind != "data") return null
        val entry = cache.optJSONObject(event.packet.reference) ?: return null
        if (entry.opt("own") != event.own || entry.opt("device") != event.toDevice ||
            (entry.has("event") && entry.text("event") != event.id)) return null
        if (!entry.has("event")) {
            entry.put("event",event.id)
            changed = true
        }
        if (entry.has("at") && entry.number("at") != event.time) return null
        if (!entry.has("at")) {
            entry.put("at",event.time)
            entry.remove("queued")
            changed = true
        }
        val expires = minOf(event.expiry,entry.number("expires"))
        if (entry.number("expires") != expires) {
            entry.put("expires",expires)
            changed = true
        }
        if (expires <= now) return null
        return JSONObject(entry.getJSONObject("content").toString()).also {
            event.authenticated(pair.room,it,expires)
        }
    }

    fun pendingRosterEvents(now: Long): List<PendingRosterEvent> {
        val regular = incomingRosterReceipts(cache,now)
        if (!row.has(SEALED_STORE)) return regular
        val sealed = sealedMailbox().rows(now).filter { !it.own && it.roster.isEmpty() &&
            it.content.has(PRIVATE_ROSTER_FIELD) }.map { PendingRosterEvent(it.id, it.at, it.content) }
        return (regular + sealed).sortedBy { it.at }.takeLast(512)
    }

    // Only remove receipts. Never roll back the ratchet or create a new send.
    fun forget(id: String) {
        forgetWhere { it.opt("event") == id }
        if (row.has(SEALED_STORE)) sealedMailbox().apply {
            val now = System.currentTimeMillis()
            filter(now, includePending = true) { it.id != id && "$" + it.id != id }
            prune(now, includePending = true) { it.id != id }
        }
    }

    fun forgetThrough(through: Long) {
        forgetWhere { it.has("event") && (!it.has("at") || it.number("at") <= through) }
        if (row.has(SEALED_STORE)) sealedMailbox().apply {
            val now = System.currentTimeMillis()
            filter(now, includePending = true) { it.at > through }
            prune(now, includePending = true) { it.at > through }
        }
    }

    private fun forgetWhere(discard: (JSONObject) -> Boolean) {
        val matches = cache.keys().asSequence().filter { discard(cache.getJSONObject(it)) }.toList()
        for (key in matches) {
            cache.remove(key)
            changed = true
        }
    }

    companion object {
        fun start(pair: ProtectedPair): AutomaticConversation {
            val row = ProtectedConversation.freshRow(pair.automaticBinding())
                .put("version",2).put("peer",pair.peer).put("mine",pair.mine).put("other",pair.other)
            return AutomaticConversation(pair,row).apply { changed = true }
        }

        fun open(pair: ProtectedPair, bytes: ByteArray): AutomaticConversation {
            require(bytes.size in 1..STATE_LIMIT)
            return AutomaticConversation(pair,json(bytes))
        }
    }
}
