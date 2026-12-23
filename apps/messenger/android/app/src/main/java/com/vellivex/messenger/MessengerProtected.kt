// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.*
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.*
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore

internal const val PROTECTED_FIELD = "com.vellivex.protected.v1"
internal const val PROTECTED_NOTICE = "Protected exchange · open Protected chats in the latest Messenger"
private const val PROTECTED_MAX = 48_000
private fun ByteArray.b64() = Base64.getEncoder().encodeToString(this)
private fun String.bytes(limit: Int = PROTECTED_MAX): ByteArray {
    require(length in 1..limit)
    return Base64.getDecoder().decode(this).also { require(it.b64() == this) }
}
internal fun protectedDigest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).b64()
private fun JSONObject.string(name: String) = get(name) as String
private fun JSONObject.octets(name: String, limit: Int = PROTECTED_MAX) = string(name).bytes(limit)
private fun protectedJson(bytes: ByteArray) = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))

// No email, IP address or private key appears in an offer. These bindings are
// checked against both the current verified SDK identities and a fresh device list.
internal class ProtectedPair(
    val owner: String, val peer: String, val room: String, val mine: String, val other: String,
    val tag: String,
    internal val continuity: String? = null,
) {
    init {
        require(owner != peer && matrixUserId(owner) == owner && matrixUserId(peer) == peer)
        require(room.isNotBlank() && mine.isNotBlank() && other.isNotBlank() && tag.length == 44)
    }
    val initiator get() = owner < peer
    override fun toString() = "ProtectedPair(private)"
}

internal fun checkedProtectedPair(owner: String, device: String, peer: String, room: String,
    code: String, reply: JSONObject): ProtectedPair {
    val all = reply.getJSONObject("device_keys")
    require(all.length() == 2)
    fun only(user: String): Pair<String, String> {
        val list = all.getJSONObject(user)
        require(list.length() == 1)
        val id = list.keys().next()
        require(id.length in 1..256 && id.all { it.code in 33..126 })
        val entry = list.getJSONObject(id)
        require(entry.opt("user_id") == user && entry.opt("device_id") == id)
        val keys = entry.getJSONObject("keys")
        val identity = listOf("ed25519", "curve25519").map {
            val v = keys.string(it + ":" + id)
            val k = Base64.getDecoder().decode(v)
            require(k.size == 32)
            k.b64()
        }
        return id to JSONArray(listOf(user, id) + identity).toString()
    }
    val local = only(owner)
    val remote = only(peer)
    require(local.first == device && code.isNotBlank())
    val sides = listOf(local.second, remote.second).sorted()
    val binding = protectedDigest(JSONArray(listOf("Vellivex paired text 1", room, code) + sides).toString())
    val continuity = protectedDigest(JSONArray(listOf("Vellivex automatic trust 1",code) + sides).toString())
    return ProtectedPair(owner, peer, room, local.first, remote.first, binding, continuity)
}

private typealias PhoneKeys = InMemorySignalProtocolStore

internal class ProtectedOffer(raw: String, val pair: ProtectedPair, sender: String) {
    private val json = protectedJson(raw.bytes(8_192))
    val address = SignalProtocolAddress(UUID.fromString(json.string("address")).toString(), 1)
    val key = IdentityKey(json.octets("identity", 80))
    val registration = json.getInt("registration")
    init {
        require(json.opt("tag") == pair.tag && json.opt("sender") == sender &&
            json.opt("device") == if (sender == pair.owner) pair.mine else pair.other)
        require(registration in 1..16380 && json.length() == 11)
        require(key.publicKey.verifySignature(json.octets("signed", 80), json.octets("signature", 128)))
        require(key.publicKey.verifySignature(json.octets("kyber", 2400), json.octets("kemSignature", 128)))
    }
    fun bundle() = PreKeyBundle(registration, 1, 1, ECPublicKey(json.octets("once", 80)),
        2, ECPublicKey(json.octets("signed", 80)), json.octets("signature", 128), key,
        3, KEMPublicKey(json.octets("kyber", 2400)), json.octets("kemSignature", 128))
    override fun toString() = "ProtectedOffer(private)"
}

// Public packet sent only within an existing verified, encrypted direct room.
// Repeated deliveries of the same packet have one stable local receipt.
internal class ProtectedPacket(val kind: String, val payload: String) {
    init {
        require(kind in setOf("offer", "start", "ack", "text") && payload.length in 1..PROTECTED_MAX)
    }
    val reference get() = protectedDigest(kind + "." + payload)
    fun content(duration: ChatExpiry): String = timedTextContent(PROTECTED_NOTICE, duration)
        .put(PROTECTED_FIELD, JSONObject().put("kind",kind).put("data",payload)).toString()
        .also { require(it.encodeToByteArray().size < 52_000) }
    override fun toString() = "ProtectedPacket(private)"
    companion object {
        fun read(json: JSONObject): ProtectedPacket? {
            val data = json.optJSONObject(PROTECTED_FIELD) ?: return null
            if (data.length()!=2 || json.has(FORWARDED_FIELD) || json.has("m.relates_to") ||
                json.has(PRIVATE_THREAD_FIELD) || json.has(VIEW_ONCE_FIELD) ||
                json.optJSONObject(EXPIRY_FIELD)?.opt("text") != PROTECTED_NOTICE) return null
            val type = data.opt("kind") as? String ?: return null
            val raw = data.opt("data") as? String ?: return null
            return try { ProtectedPacket(type, raw) } catch (_: IllegalArgumentException) { null }
        }
    }
}

internal class ProtectedEvent(val packet: ProtectedPacket, val id: String, val time: Long,
    val expiry: Long, val own: Boolean) {
    override fun toString() = "ProtectedEvent(private)"
}
internal class ProtectedLine(val event: ProtectedEvent, val text: String,
    val expires: Long, val group: PrivateThreadPost?) {
    override fun toString() = "ProtectedLine(private)"
}
internal enum class ProtectedStage { New, Exchange, Compare, Waiting, Confirm, Active }
internal class ProtectedView(val stage: ProtectedStage, val pin: String?, val identity: String,
    val lines: List<ProtectedLine>, val pending: String?, val incomplete: Boolean) {
    override fun toString() = "ProtectedView(private)"
}
internal sealed interface ProtectedAction {
    data object Refresh : ProtectedAction
    data object Finish : ProtectedAction
    data object Start : ProtectedAction
    class Approve(val identity: String, val numbers: String) : ProtectedAction
    class Resend(val reference: String) : ProtectedAction
    class Write(val identity: String, val text: String, val group: PrivateThreadPost? = null) : ProtectedAction
}

// Each operation works on a private copy under the repository lock. The caller
// persists the new session, pending ciphertext and local receipts atomically,
// before any network write. No key or plaintext is returned to a send queue.
internal class ProtectedConversation private constructor(val pair: ProtectedPair, private val row: JSONObject) {
    private val local get() = ProtectedOffer(row.string("local"), pair, pair.owner)
    private val remote get() = ProtectedOffer(row.string("remote"), pair, pair.peer)
    private val known get() = row.has("remote")
    private val agreed get() = row.optBoolean("agreed")
    private val ready get() = row.optBoolean("ready")
    private val identity get() = protectedDigest(pair.tag + ":" + row.string("local") + ":" + row.optString("remote"))
    private val cache get() = row.getJSONObject("cache")
    private val session get() = row.has("session")
    var changed = false
        private set
    var incomplete = false
        private set
    init {
        require(row.opt("version") == 1 && row.opt("tag") == pair.tag && row.opt("user") == pair.owner)
        require(!ready || known && agreed && session)
        require(!session || agreed && known && !row.has("prekeys"))
    }
    override fun toString() = "ProtectedConversation(private)"
    fun persisted() { changed = false }
    fun save() = row.toString().encodeToByteArray().also { require(it.size <= 950_000) }
    private fun comparison(): String = NumericFingerprintGenerator(5200).createFor(2,
        (pair.owner + "|" + pair.tag + "|" + protectedDigest(row.string("local"))).encodeToByteArray(), local.key,
        (pair.peer + "|" + pair.tag + "|" + protectedDigest(row.string("remote"))).encodeToByteArray(), remote.key)
        .displayableFingerprint.displayText.also { check(it.matches(Regex("[0-9]{60}"))) }

    private fun keys(): PhoneKeys {
        val raw = row.octets("secret")
        val key = try { IdentityKeyPair(raw) } finally { raw.fill(0) }
        require(local.key == key.publicKey && local.key != remote.key)
        val store = PhoneKeys(key, local.registration)
        store.saveIdentity(remote.address, remote.key)
        if (session) {
            val saved = row.octets("session", 320_000)
            try { store.storeSession(remote.address, SessionRecord(saved)) } finally { saved.fill(0) }
        } else {
            val keys = row.getJSONObject("prekeys")
            store.storePreKey(1, PreKeyRecord(keys.octets("once")))
            store.storeSignedPreKey(2, SignedPreKeyRecord(keys.octets("signed")))
            store.storeKyberPreKey(3, KyberPreKeyRecord(keys.octets("kyber")))
        }
        return store
    }
    private fun commit(store: PhoneKeys) {
        require(store.getIdentity(remote.address) == remote.key && store.containsSession(remote.address))
        val raw = store.loadSession(remote.address).serialize()
        try { row.put("session", raw.b64()) } finally { raw.fill(0) }
        row.remove("prekeys")
        changed = true
    }

    private fun queue(packet: ProtectedPacket): ProtectedPacket {
        check(!row.has("pending"))
        row.put("pending", JSONObject().put("kind",packet.kind).put("data",packet.payload))
        changed = true
        return packet
    }
    private fun pending() = row.optJSONObject("pending")?.let { ProtectedPacket(it.string("kind"), it.string("data")) }
    fun delivered(packet: ProtectedPacket) {
        if (packet.reference != pending()?.reference) return
        row.remove("pending")
        if (packet.kind == "ack") row.put("ready",true)
        changed = true
    }
    fun offer() = queue(ProtectedPacket("offer", row.string("local")))
    fun resume(reference: String): ProtectedPacket = checkNotNull(pending()).also { check(it.reference == reference) }
    fun confirm(action: ProtectedAction.Approve): ProtectedPacket? {
        check(known && !agreed && !session && pending()==null && action.identity==identity && action.numbers==comparison())
        row.put("agreed",true)
        changed = true
        if (!pair.initiator) return null
        return encrypt("start", null)
    }
    fun acknowledge(): ProtectedPacket {
        check(agreed && session && !ready && !pair.initiator && pending()==null)
        return encrypt("ack",null)
    }
    private fun encrypt(kind: String, body: JSONObject?): ProtectedPacket {
        check(known && agreed && pending()==null)
        val store = keys()
        if (kind=="start") {
            check(!session && pair.initiator)
            SessionBuilder(store,remote.address,local.address).process(remote.bundle())
        } else check(session)
        val clear = JSONObject().put("sender",pair.owner).put("target",pair.peer).put("tag",pair.tag)
            .put("kind",kind).put("mine",protectedDigest(row.string("local")))
            .put("other",protectedDigest(row.string("remote"))).put("content",body)
            .toString().encodeToByteArray()
        val encrypted = try { SessionCipher(store,local.address,remote.address).encrypt(clear) } finally { clear.fill(0) }
        check(encrypted.type == if (kind=="start") CiphertextMessage.PREKEY_TYPE else CiphertextMessage.WHISPER_TYPE)
        val result = ProtectedPacket(kind,encrypted.serialize().b64())
        commit(store)
        return queue(result)
    }

    private fun cache(event: ProtectedPacket, content: JSONObject, expires: Long, own: Boolean, anchor: String?) {
        val id = event.reference
        check(!cache.has(id))
        val entry = JSONObject().put("own",own).put("expires",expires).put("content",content)
        if (anchor!=null) entry.put("event",anchor)
        cache.put(id,entry)
        while (cache.length()>120 || cache.toString().encodeToByteArray().size > 500_000) {
            val oldest = cache.keys().asSequence().filter { it != id }.minByOrNull {
                cache.getJSONObject(it).getLong("expires")
            } ?: error("Archive size")
            cache.remove(oldest)
        }
        changed = true
    }
    fun write(action: ProtectedAction.Write, duration: ChatExpiry, now: Long): ProtectedPacket {
        check(ready && action.identity==identity && pending()==null)
        require(privateCopyTextAllowed(action.text) && action.text.encodeToByteArray().size <= 3000)
        val content = if (action.group==null) timedTextContent(action.text,duration)
            else checkNotNull(action.group.content(pair.owner,pair.peer,action.text,duration))
        val packet = encrypt("text",content)
        cache(packet,content,Math.addExact(now,duration.millis),true,null)
        return packet
    }

    private fun decrypt(packet: ProtectedPacket): Pair<PhoneKeys,JSONObject> {
        val store = keys()
        val cipher = SessionCipher(store,local.address,remote.address)
        val data = packet.payload.bytes()
        val clear = if (packet.kind=="start") cipher.decrypt(PreKeySignalMessage(data))
            else cipher.decrypt(SignalMessage(data))
        val entry = try { protectedJson(clear) } finally { clear.fill(0) }
        check(entry.opt("sender")==pair.peer && entry.opt("target")==pair.owner && entry.opt("tag")==pair.tag &&
            entry.opt("kind")==packet.kind && entry.opt("mine")==protectedDigest(row.string("remote")) &&
            entry.opt("other")==protectedDigest(row.string("local")))
        return store to entry
    }
    private fun receive(e: ProtectedEvent, now: Long) {
        val packet = e.packet
        if (e.own) {
            delivered(packet)
            return
        }
        if (packet.kind=="offer") {
            ProtectedOffer(packet.payload, pair, pair.peer)
            if (known) check(row.string("remote")==packet.payload)
            else { row.put("remote",packet.payload); changed=true }
            return
        }
        if (!known || !agreed) return
        if (packet.kind=="start") {
            if (pair.initiator || session) return
            val (store,_) = decrypt(packet)
            check(!store.containsPreKey(1) && store.hasKyberPreKeyBeenUsed(3))
            commit(store)
        } else if (packet.kind=="ack") {
            if (!pair.initiator || !session || ready) return
            val (store,_) = decrypt(packet)
            commit(store)
            row.put("ready",true)
        } else if (ready && !cache.has(packet.reference)) {
            val (store,entry) = decrypt(packet)
            val content = entry.getJSONObject("content")
            val text = checkNotNull(parseTimedText(content,e.time))
            val expires = minOf(e.expiry,text.expiresAt)
            if (content.has(PRIVATE_THREAD_FIELD)) checkNotNull(readThreadPost(content,pair.owner,pair.peer,pair.peer,text.text))
            commit(store)
            if (expires > now) cache(packet,content,expires,false,e.id)
        }
    }

    fun ingest(events: List<ProtectedEvent>, now: Long) {
        require(events.size <= 200 && now>0)
        val accepted = events.filter { it.time>0 && it.expiry>now && it.id.startsWith('$') }.sortedBy { it.time }
        val expired = cache.keys().asSequence().filter { cache.getJSONObject(it).getLong("expires") <= now }.toList()
        expired.forEach { cache.remove(it); changed=true }
        if (pending()?.kind=="text" && !cache.has(pending()?.reference)) {
            row.remove("pending")
            changed=true
        }
        // A changed offer never authorizes a new device. Restart with a new direct room.
        for (e in accepted.filter { it.packet.kind=="offer" }) receive(e,now)
        for (e in accepted.filter { it.packet.kind!="offer" }.sortedBy { it.packet.kind=="text" }) {
            try { receive(e,now) }
            catch (_: DuplicateMessageException) { /* Receipt was discarded or the ciphertext was repeated. */ }
            catch (_: Exception) { incomplete=true }
        }
    }
    fun view(events: List<ProtectedEvent>, now: Long): ProtectedView {
        val lines = mutableListOf<ProtectedLine>()
        val offered = mutableSetOf<String>()
        for (e in events.sortedBy { it.time }) {
            if (e.expiry<=now || e.time<=0 || !e.id.startsWith('$') || e.packet.kind!="text") continue
            val id = e.packet.reference
            val item = cache.optJSONObject(id) ?: continue
            if (item.getBoolean("own")!=e.own || (item.has("event") && item.string("event")!=e.id)) continue
            if (!offered.add(id)) continue
            if (!item.has("event")) { item.put("event",e.id); changed=true }
            val body = item.getJSONObject("content")
            val timed = parseTimedText(body,e.time) ?: continue
            val expires = minOf(timed.expiresAt,e.expiry,item.getLong("expires"))
            if (expires != item.getLong("expires")) { item.put("expires",expires); changed=true }
            if (expires<=now) continue
            val group = if (body.has(PRIVATE_THREAD_FIELD))
                readThreadPost(body,pair.owner,pair.peer,if(e.own) pair.owner else pair.peer,timed.text) ?: continue else null
            lines.add(ProtectedLine(e, if(group==null) timed.text else timed.text.removePrefix(group.thread.prefix()), expires, group))
        }
        val stage = when {
            ready -> ProtectedStage.Active
            !known -> ProtectedStage.Exchange
            !agreed -> ProtectedStage.Compare
            session && !pair.initiator -> ProtectedStage.Confirm
            else -> ProtectedStage.Waiting
        }
        return ProtectedView(stage, if (stage==ProtectedStage.Compare) comparison() else null, identity,
            lines.sortedByDescending { it.event.time },pending()?.reference,incomplete)
    }

    companion object {
        fun start(pair: ProtectedPair) = ProtectedConversation(pair, freshRow(pair)).apply { changed=true }

        // Both session types generate independent identities and one-time key material.
        internal fun freshRow(pair: ProtectedPair): JSONObject {
            val id = IdentityKeyPair.generate()
            val one = ECKeyPair.generate()
            val signed = ECKeyPair.generate()
            val kem = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val stamp = System.currentTimeMillis()
            val sig = id.privateKey.calculateSignature(signed.publicKey.serialize())
            val ksig = id.privateKey.calculateSignature(kem.publicKey.serialize())
            val public = JSONObject().put("address",UUID.randomUUID().toString()).put("sender",pair.owner)
                .put("device",pair.mine).put("tag",pair.tag).put("registration",SecureRandom().nextInt(16380)+1)
                .put("identity",id.publicKey.serialize().b64()).put("once",one.publicKey.serialize().b64())
                .put("signed",signed.publicKey.serialize().b64()).put("signature",sig.b64())
                .put("kyber",kem.publicKey.serialize().b64()).put("kemSignature",ksig.b64())
            val prekeys = JSONObject().put("once",PreKeyRecord(1,one).serialize().b64())
                .put("signed",SignedPreKeyRecord(2,stamp,signed,sig).serialize().b64())
                .put("kyber",KyberPreKeyRecord(3,stamp,kem,ksig).serialize().b64())
            val secret=id.serialize()
            val data=try { JSONObject().put("secret",secret.b64()) } finally { secret.fill(0) }
            return data.put("user",pair.owner).put("version",1).put("tag",pair.tag)
                .put("local",public.toString().encodeToByteArray().b64()).put("prekeys",prekeys).put("cache",JSONObject())
        }
        fun open(pair: ProtectedPair, bytes: ByteArray) = ProtectedConversation(pair, protectedJson(bytes))
    }
}
