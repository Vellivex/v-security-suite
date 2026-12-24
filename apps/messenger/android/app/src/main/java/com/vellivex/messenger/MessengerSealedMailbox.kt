// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Optional
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.metadata.SealedSessionCipher
import org.signal.libsignal.metadata.certificate.CertificateValidator
import org.signal.libsignal.metadata.certificate.ServerCertificate
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore

// Provisioning and setup still identify both Matrix parties. Only the separate
// deposit request is unauthenticated. Addresses, size, timing and mailbox remain
// visible. Never put this capability, the local read secret or the wire in logs.
internal const val SEALED_CONTROL = "com.vellivex.sealed_mailbox.v1"
private const val SEALED_TEXT = "com.vellivex.sealed_text.v1"
internal const val SEALED_STORE = "sealedMailbox"
private const val SEVEN_DAYS = 604_800_000L
private const val SKEW = 300_000L
private val rng = SecureRandom()

private fun ByteArray.url() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun randomSecret(size: Int) = ByteArray(size).also(rng::nextBytes).let {
    try { it.url() } finally { it.fill(0) }
}

private fun String.unpacked(min: Int, max: Int = min): ByteArray {
    require(length in ((min * 4 + 2) / 3)..((max * 4 + 2) / 3))
    val bytes = Base64.getUrlDecoder().decode(this)
    require(bytes.size in min..max && bytes.url() == this)
    return bytes
}

private fun String.field(size: Int): String = also { unpacked(size).fill(0) }
private fun mailbox(read: String): String {
    val secret = read.unpacked(32)
    return try { MessageDigest.getInstance("SHA-256").digest(secret).url() }
    finally { secret.fill(0) }
}

private fun JSONObject.string(key: String) = opt(key) as? String ?: error("Invalid sealed value")
private fun JSONObject.long(key: String): Long = when (val value = opt(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> error("Invalid sealed number")
}
private fun String.checkpoint() = also {
    require(it.isNotBlank() && it.encodeToByteArray(throwOnInvalidSequence = true).size <= 4096)
}

private fun JSONObject.limit() = toString().encodeToByteArray().let {
    try { it.size } finally { it.fill(0) }
}

internal class SealedStatus(val local: Boolean, val remote: Boolean, val pending: Boolean, val revoking: Boolean,
    val checkpoint: String?) {
    val ready get() = local && remote && !revoking
    override fun toString() = "SealedStatus(private)"
}

internal class SealedMail internal constructor(
    val id: String, val at: Long, val expires: Long, val checkpoint: String,
    private val destination: String,
    private val access: String, private val wire: String
) {
    // Detached body. Neither an access token nor an account ID belongs on this request.
    val body: JSONObject get() = JSONObject().put("mailbox", destination).put("access", access)
        .put("id", id).put("data", wire)
    internal fun same(other: SealedMail) = id == other.id && destination == other.destination &&
        at == other.at && expires == other.expires && checkpoint == other.checkpoint && access == other.access && wire == other.wire
    override fun toString() = "SealedMail(private)"
}

internal class SealedLine internal constructor(val id: String, val text: String, val at: Long,
    val expires: Long, val own: Boolean, val checkpoint: String) {
    override fun toString() = "SealedLine(private)"
}

private fun JSONObject.line() = SealedLine("sealed-" + string("id").field(16), string("text"),
    long("at"), long("expires"), get("own") as Boolean, string("checkpoint").checkpoint())

private fun parseLine(id: String, body: JSONObject, at: Long, own: Boolean, checkpoint: String): JSONObject {
    require(at in 1..Long.MAX_VALUE - SEVEN_DAYS - SKEW)
    require(body.opt("msgtype") == "m.text" && body.limit() <= AUTOMATIC_MAX_CONTENT)
    val timed = if (body.has(EXPIRY_FIELD)) {
        require(body.length() == 3 && body.getJSONObject(EXPIRY_FIELD).length() == 3)
        requireNotNull(parseTimedText(body, at))
    } else {
        require(body.length() == 2)
        null
    }
    val text = timed?.text ?: body.string("body")
    require(text.isNotBlank() && text.encodeToByteArray(throwOnInvalidSequence = true).size <= 4096 &&
        messengerTransferName(text) == null)
    return JSONObject().put("id", id.field(16)).put("own", own).put("at", at)
        .put("expires", timed?.expiresAt ?: Long.MAX_VALUE).put("text", text).put("checkpoint", checkpoint.checkpoint())
}

private typealias SealedKeys = InMemorySignalProtocolStore

/**
 * A private view of one already authenticated automatic pair under AutomaticChannels.change.
 * Every key operation uses a disposable copy of the existing libsignal store. The same
 * encrypted Android Keystore record holds ratchet, capabilities, receipts and outbox.
 * Never save a second independent copy of this ratchet, even during a pending send.
 */
internal class SealedMailbox(
    private val pair: ProtectedPair, private val row: JSONObject,
    private val local: ProtectedOffer, private val remote: ProtectedOffer,
    private val keys: () -> SealedKeys, private val commit: (SealedKeys) -> Unit,
    private val change: () -> Unit
) {
    init {
        require(pair.continuity != null && row.opt("active") == true && row.has("session") &&
            local.address != remote.address && local.key != remote.key)
    }
    private val state = if (row.has(SEALED_STORE)) row.getJSONObject(SEALED_STORE) else JSONObject()
    private val source get() = state.optJSONObject("local")
    private val target get() = state.optJSONObject("remote")
    private val waiting get() = state.optJSONObject("outbox")
    private val revoking get() = state.opt("revoking") == true
    private fun changed() {
        row.put(SEALED_STORE, state)
        change()
    }
    override fun toString() = "SealedMailbox(private)"

    fun status(): SealedStatus {
        val valid = target?.takeUnless { state.opt("invalidOffer") == true }
        return SealedStatus(!revoking && source?.opt("posted") == true, valid != null, waiting != null, revoking,
            valid?.string("checkpoint")?.checkpoint())
    }

    private fun readRequest(): JSONObject? {
        val box = source ?: return null
        val secret = box.string("read")
        check(box.string("mailbox") == mailbox(secret))
        return JSONObject().put("mailbox", box.string("mailbox")).put("read", secret)
    }

    fun provision(): JSONObject {
        check(!revoking)
        if (source == null) {
            val read = randomSecret(32)
            val access = randomSecret(32)
            val name = mailbox(read)
            check(access != read && name != target?.opt("mailbox"))
            val generation = if (state.has("generation")) state.long("generation") + 1L else 1L
            check(generation > 0L)
            state.put("generation", generation).put("local", JSONObject()
                .put("mailbox", name).put("read", read).put("access", access))
            changed()
        }
        return checkNotNull(readRequest()).put("access", checkNotNull(source).string("access"))
    }

    // This object is always inside a ratcheted, authenticated Matrix setup message.
    // The read secret never goes to the peer, even inside the encrypted channel.
    fun introduction(checkpoint: String): JSONObject {
        check(!revoking)
        val box = checkNotNull(source)
        return JSONObject().put(SEALED_CONTROL, JSONObject().put("generation", state.long("generation"))
            .put("mailbox", box.string("mailbox")).put("access", box.string("access")).put("checkpoint", checkpoint.checkpoint()))
    }

    fun introducing(reference: String) {
        state.put("introducing", reference)
        changed()
    }

    fun posted(reference: String) {
        if (!revoking && state.opt("introducing") == reference) {
            checkNotNull(source).put("posted", true)
            state.remove("introducing")
            changed()
        }
    }

    fun offered(content: JSONObject) {
        try { acceptIntroduction(content) }
        catch (failure: Exception) {
            // Only authenticated peer controls enter here. An invalid refresh
            // cannot leave an older destination active.
            state.put("invalidOffer", true)
            state.remove("outbox")
            changed()
            throw failure
        }
    }

    private fun acceptIntroduction(content: JSONObject) {
        val offer = content.getJSONObject(SEALED_CONTROL)
        require(content.length() == 1 && offer.length() == 4)
        val checkpoint = offer.string("checkpoint").checkpoint()
        val next = offer.long("generation")
        val name = offer.string("mailbox").field(32)
        val access = offer.string("access").field(32)
        require(next > 0 && name != access && name != source?.opt("mailbox"))
        val old = target
        if (old != null) {
            if (next < old.long("generation")) return
            if (next == old.long("generation")) {
                check(old.string("mailbox") == name && old.string("access") == access)
                state.remove("invalidOffer")
                old.put("checkpoint", checkpoint)
                changed()
                return
            }
            require(old.string("mailbox") != name && old.string("access") != access)
        }
        state.remove("invalidOffer")
        state.put("remote", JSONObject().put("generation", next).put("checkpoint", checkpoint).put("mailbox", name).put("access", access))
        // A packet that may already have been delivered can never be readdressed.
        state.remove("outbox")
        changed()
    }

    fun revoke(): JSONObject? {
        val body = readRequest() ?: return null
        state.put("revoking", true)
        state.remove("introducing")
        state.remove("outbox")
        changed()
        return body
    }

    fun revoked() {
        check(revoking)
        state.remove("revoking")
        state.remove("local")
        state.remove("seen")
        changed()
    }

    fun poll(): JSONObject? = if (status().ready) readRequest() else null

    private fun cipher(store: SealedKeys): SealedSessionCipher {
        val record = store.loadSession(remote.address)
        check(store.identityKeyPair.publicKey == local.key && store.getIdentity(remote.address) == remote.key &&
            record.localIdentityKey == local.key && record.remoteIdentityKey == remote.key)
        return SealedSessionCipher(store, UUID.fromString(local.address.name), null, local.address.deviceId)
    }

    // The pinned per-room protocol identity is the trust root for this pair only.
    // This is a peer certificate, never a service attestation or a Signal account.
    private fun encrypt(store: SealedKeys, message: JSONObject, now: Long): String {
        val leaf = ECKeyPair.generate()
        val issuer = ServerCertificate(store.identityKeyPair.privateKey, 1, leaf.publicKey)
        val certificate = issuer.issue(leaf.privateKey, local.address.name, Optional.empty(),
            local.address.deviceId, local.key.publicKey, now + SEVEN_DAYS + SKEW)
        val clear = paddedMessageBytes(message.toString())
        return try {
            val bytes = cipher(store).encrypt(remote.address, certificate, clear)
            check(bytes.size in 32..65_536)
            bytes.url()
        } finally { clear.fill(0) }
    }

    fun send(content: JSONObject, now: Long, checkpoint: String): SealedMail {
        filter(now) { true }
        check(status().ready && waiting == null)
        val id = randomSecret(16)
        val line = parseLine(id, content, now, true, checkpoint)
        val peerBox = checkNotNull(target)
        val destination = peerBox.string("mailbox")
        val message = JSONObject().put("mode", SEALED_TEXT).put("id", id).put("at", now)
            .put("room", pair.room).put("tag", pair.tag).put("sender", pair.owner).put("recipient", pair.peer)
            .put("from", checkNotNull(source).string("mailbox")).put("to", destination).put("content", content)
            .put("checkpoint", checkpoint)
        val store = keys()
        val wire = encrypt(store, message, now)
        val item = JSONObject().put("line", line).put("data", wire).put("destination", destination)
        commit(store)
        state.put("outbox", item)
        changed()
        return checkNotNull(pending(now))
    }

    fun pending(now: Long): SealedMail? {
        check(now > 0)
        val out = waiting ?: return null
        val line = out.getJSONObject("line").line()
        if (now >= minOf(line.expires, line.at + SEVEN_DAYS)) {
            state.remove("outbox")
            changed()
            return null
        }
        check(status().ready && line.at <= now + SKEW)
        val peerBox = checkNotNull(target)
        check(out.string("destination") == peerBox.string("mailbox"))
        return SealedMail(out.getJSONObject("line").string("id"), line.at, line.expires, line.checkpoint,
            peerBox.string("mailbox"), peerBox.string("access"), out.string("data"))
    }

    fun discard(id: String) {
        if (waiting?.getJSONObject("line")?.opt("id") == id) {
            state.remove("outbox")
            changed()
        }
    }

    fun sent(id: String, now: Long) {
        if (pending(now)?.id != id) return
        remember(checkNotNull(waiting).getJSONObject("line"))
        discard(id)
    }

    private fun remember(line: JSONObject) {
        val items = state.optJSONArray("lines") ?: JSONArray().also { state.put("lines", it) }
        items.put(line)
        while (items.length() > 100 || items.toString().encodeToByteArray().size > 112_000) items.remove(0)
        changed()
    }

    // Control the maximum retained size separately from SDK timeline receipts.
    fun filter(now: Long, includePending: Boolean = false, keep: (SealedLine) -> Boolean) {
        require(now > 0)
        waiting?.getJSONObject("line")?.let {
            val item = it.line()
            if (item.expires <= now || item.at + SEVEN_DAYS <= now || (includePending && !keep(item))) discard(it.string("id"))
        }
        val items = state.optJSONArray("lines") ?: return
        for (i in items.length() - 1 downTo 0) {
            val item = items.getJSONObject(i).line()
            if (item.expires <= now || !keep(item)) {
                items.remove(i)
                changed()
            }
        }
    }
    fun lines(now: Long): List<SealedLine> {
        filter(now) { true }
        val items = state.optJSONArray("lines") ?: return emptyList()
        return (0 until items.length()).map { items.getJSONObject(it).line() }.sortedBy { it.at }
    }

    // Consume only an established session. Never let a mailbox start a new pair
    // or choose the sender, the published signer, the trust root or the device.
    private fun decrypt(id: String, data: String, now: Long): Pair<SealedKeys, JSONObject> {
        val store = keys()
        val validator = CertificateValidator(remote.key.publicKey)
        val opened = cipher(store).decrypt(validator, data.unpacked(32, 65_536), now)
        val clear = opened.paddedMessage
        val msg = try {
            require(opened.senderUuid == remote.address.name && opened.deviceId == remote.address.deviceId &&
                !opened.senderE164.isPresent && !opened.groupId.isPresent &&
                opened.ciphertextMessageType == CiphertextMessage.WHISPER_TYPE)
            require(clear.size in 2..49_152)
            JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
        } finally { clear.fill(0) }
        val at = msg.long("at")
        require(msg.length() == 11 && msg.opt("mode") == SEALED_TEXT && msg.opt("id") == id &&
            msg.opt("room") == pair.room && msg.opt("tag") == pair.tag && msg.opt("sender") == pair.peer &&
            msg.opt("recipient") == pair.owner && msg.opt("from") == checkNotNull(target).string("mailbox") &&
            msg.opt("to") == checkNotNull(source).string("mailbox") && at <= now + SKEW &&
            now - at <= SEVEN_DAYS + SKEW)
        val line = parseLine(id, msg.getJSONObject("content"), at, false, msg.string("checkpoint"))
        return store to line
    }

    fun receive(response: JSONObject, now: Long, request: JSONObject,
        verifyCheckpoint: (String) -> Unit = {}): JSONObject? {
        require(now in 1..Long.MAX_VALUE - SKEW)
        val current = checkNotNull(poll())
        require(request.length() == 2 && request.opt("mailbox") == current.opt("mailbox") &&
            request.opt("read") == current.opt("read"))
        val messages = response.getJSONArray("messages")
        require(response.length() == 2 && response.opt("more") is Boolean && messages.length() in 0..8 &&
            response.limit() <= 140_000)
        filter(now) { true }
        if (messages.length() == 0) return null
        val batch = linkedMapOf<String, String>()
        for (i in 0 until messages.length()) {
            val entry = messages.getJSONObject(i)
            val id = entry.string("id").field(16)
            require(entry.length() == 2 && !batch.containsKey(id))
            batch[id] = entry.string("data")
        }

        val ack = JSONArray()
        val receipts = state.optJSONArray("seen") ?: JSONArray()
        for ((id, data) in batch) {
            val hash = protectedDigest(data)
            val known = (0 until receipts.length()).firstOrNull { receipts.getJSONObject(it).opt("id") == id }
            if (known != null) {
                // A failed acknowledgment can be retried only for the original bytes.
                if (receipts.getJSONObject(known).opt("hash") == hash) ack.put(id)
                continue
            }
            val (store, line) = try { decrypt(id, data, now) } catch (_: Exception) { continue }
            verifyCheckpoint(line.string("checkpoint"))
            commit(store)
            if (line.long("expires") > now) remember(line)
            receipts.put(JSONObject().put("id", id).put("hash", hash))
            while (receipts.length() > 128) receipts.remove(0)
            state.put("seen", receipts)
            changed()
            ack.put(id)
        }
        // Never delete unverified ciphertext on the server or present it as read.
        check(ack.length() > 0) { "The sealed delivery could not be verified." }
        return current.put("ids", ack)
    }
}
