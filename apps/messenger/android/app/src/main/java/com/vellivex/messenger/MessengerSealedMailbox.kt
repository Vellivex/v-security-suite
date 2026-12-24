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
private const val SEALED_PAYLOAD = "com.vellivex.sealed_payload.v1"
internal const val SEALED_STORE = "sealedMailbox"
private const val SEVEN_DAYS = 604_800_000L
private const val SKEW = 300_000L
private val rng = SecureRandom()

private fun ByteArray.url() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun randomSecret(size: Int) = ByteArray(size).also(rng::nextBytes).let {
    try { it.url() } finally { it.fill(0) }
}

internal fun newSealedReference() = randomSecret(16)

private fun String.checkedRoster() = also {
    if (isNotEmpty()) {
        require(length == 44)
        val raw = Base64.getDecoder().decode(this)
        require(raw.size == 32 && Base64.getEncoder().encodeToString(raw) == this)
    }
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
    val checkpoint: String?, val automaticLocal: Boolean = false, val automaticRemote: Boolean = false,
    val automaticPending: Boolean = false) {
    val ready get() = local && remote && !revoking
    val automaticReady get() = automaticLocal && automaticRemote && !revoking
    override fun toString() = "SealedStatus(private)"
}

internal class SealedMail internal constructor(
    val id: String, val at: Long, val expires: Long, val checkpoint: String,
    private val destination: String,
    private val access: String, private val wire: String,
    val eventId: String? = null, val roster: String = ""
) {
    // Detached body. Neither an access token nor an account ID belongs on this request.
    val body: JSONObject get() = JSONObject().put("mailbox", destination).put("access", access)
        .put("id", id).put("data", wire)
    internal fun same(other: SealedMail) = id == other.id && destination == other.destination &&
        at == other.at && expires == other.expires && checkpoint == other.checkpoint && access == other.access &&
        wire == other.wire && eventId == other.eventId && roster == other.roster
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
    private val queued get() = state.optJSONObject("automaticOutbox")
    private val revoking get() = state.opt("revoking") == true
    private fun changed() {
        row.put(SEALED_STORE, state)
        change()
    }
    override fun toString() = "SealedMailbox(private)"

    fun status(roster: String = ""): SealedStatus {
        val valid = target?.takeUnless { state.opt("invalidOffer") == true }
        // An Alpha 50 destination with no version flags was shared manually.
        // A fresh automatic capability never opts either phone into that path.
        val legacy = valid != null && valid.opt("legacy") != false
        return SealedStatus(!revoking && source?.opt("posted") == true, legacy, waiting != null, revoking,
            valid?.string("checkpoint")?.checkpoint(), !revoking && source?.opt("roster") == roster,
            valid?.opt("roster") == roster, queued != null)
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
    fun introduction(checkpoint: String, roster: String? = null): JSONObject {
        check(!revoking)
        val box = checkNotNull(source)
        val offer = JSONObject().put("generation", state.long("generation")).put("mailbox", box.string("mailbox"))
            .put("access", box.string("access")).put("checkpoint", checkpoint.checkpoint())
        if (roster != null) {
            val serial = box.optLong("serial", 0) + 1
            check(serial > 0)
            offer.put("roster", roster.checkedRoster()).put("serial", serial)
            box.put("serial", serial)
            changed()
        }
        return JSONObject().put(SEALED_CONTROL, offer)
    }

    fun introducing(reference: String, roster: String? = null) {
        state.put("introducing", reference)
        state.put("introducingRoster", roster)
        changed()
    }

    fun posted(reference: String) {
        if (!revoking && state.opt("introducing") == reference) {
            val box = checkNotNull(source)
            if (state.has("introducingRoster")) box.put("roster", state.string("introducingRoster"))
            else box.put("posted", true)
            state.remove("introducing")
            state.remove("introducingRoster")
            changed()
        }
    }

    fun offered(content: JSONObject, automatic: Boolean = false) {
        try { acceptIntroduction(content, automatic) }
        catch (failure: Exception) {
            // Only authenticated peer controls enter here. An invalid refresh
            // cannot leave an older destination active.
            state.put("invalidOffer", true)
            state.remove("outbox")
            state.remove("automaticOutbox")
            changed()
            throw failure
        }
    }

    private fun acceptIntroduction(content: JSONObject, automatic: Boolean) {
        val offer = content.getJSONObject(SEALED_CONTROL)
        require(content.length() == 1 && offer.length() == if (automatic) 6 else 4)
        val roster = if (automatic) offer.string("roster").checkedRoster() else null
        val serial = if (automatic) offer.long("serial").also { require(it > 0) } else 0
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
                if (automatic) {
                    if (serial <= old.optLong("serial", 0)) return
                    old.put("roster", roster).put("serial", serial)
                } else old.put("legacy", true)
                state.remove("invalidOffer")
                old.put("checkpoint", checkpoint)
                changed()
                return
            }
            require(old.string("mailbox") != name && old.string("access") != access)
        }
        state.remove("invalidOffer")
        val fresh = JSONObject().put("generation", next).put("checkpoint", checkpoint)
            .put("mailbox", name).put("access", access).put("legacy", !automatic)
        if (automatic) fresh.put("roster", roster).put("serial", serial)
        state.put("remote", fresh)
        // A packet that may already have been delivered can never be readdressed.
        state.remove("outbox")
        state.remove("automaticOutbox")
        changed()
    }

    fun revoke(): JSONObject? {
        val body = readRequest() ?: return null
        state.put("revoking", true)
        state.remove("introducing")
        state.remove("introducingRoster")
        state.remove("outbox")
        state.remove("automaticOutbox")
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

    fun poll(roster: String = ""): JSONObject? = status(roster).let {
        if (it.automaticReady || (roster.isEmpty() && it.ready)) readRequest() else null
    }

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
        check(status().ready && waiting == null && queued == null)
        val id = randomSecret(16)
        val line = parseLine(id, content, now, true, checkpoint)
        stage(id, content, now, checkpoint, line, null)
        return checkNotNull(pending(now))
    }

    private fun payload(id: String, content: JSONObject, at: Long, checkpoint: String,
        roster: String, reference: String, own: Boolean): JSONObject {
        require(at in 1..Long.MAX_VALUE - SEVEN_DAYS - SKEW)
        val event = sealedEventId(pair.room, if (own) pair.owner else pair.peer, reference)
        val expires = sealedPayloadExpiry(content, at, pair.owner.substringAfter(':'), roster.isNotEmpty())
        return JSONObject().put("id", id.field(16)).put("event", event).put("at", at).put("own", own)
            .put("expires", expires).put("roster", roster.checkedRoster()).put("checkpoint", checkpoint.checkpoint())
            .put("content", JSONObject(content.toString()))
    }

    fun prepare(content: JSONObject, now: Long, checkpoint: String, roster: String, reference: String): SealedMail {
        filter(now) { true }
        check(status(roster).automaticReady && waiting == null && queued == null)
        val id = randomSecret(16)
        val row = payload(id, content, now, checkpoint, roster, reference, true)
        check(!hasEvent(row.string("event")))
        stage(id, row.getJSONObject("content"), now, checkpoint, row, reference)
        return checkNotNull(automaticPending(now))
    }

    private fun stage(id: String, content: JSONObject, now: Long, checkpoint: String,
        line: JSONObject, reference: String?) {
        val peerBox = checkNotNull(target)
        val destination = peerBox.string("mailbox")
        val message = JSONObject().put("mode", if (reference == null) SEALED_TEXT else SEALED_PAYLOAD)
            .put("id", id).put("at", now)
            .put("room", pair.room).put("tag", pair.tag).put("sender", pair.owner).put("recipient", pair.peer)
            .put("from", checkNotNull(source).string("mailbox")).put("to", destination).put("content", content)
            .put("checkpoint", checkpoint)
        if (reference != null) message.put("reference", reference).put("roster", line.string("roster"))
        require(message.limit() <= 49_152)
        val store = keys()
        val wire = encrypt(store, message, now)
        val item = JSONObject().put("line", line).put("data", wire).put("destination", destination)
        commit(store)
        state.put(if (reference == null) "outbox" else "automaticOutbox", item)
        changed()
    }

    fun pending(now: Long): SealedMail? = pending(now, waiting)
    fun automaticPending(now: Long): SealedMail? = pending(now, queued)

    private fun pending(now: Long, out: JSONObject?): SealedMail? {
        check(now > 0)
        val line = out?.getJSONObject("line") ?: return null
        val id = line.string("id").field(16)
        val at = line.long("at")
        val expires = line.long("expires")
        if (now >= minOf(expires, at + SEVEN_DAYS)) {
            discard(id)
            return null
        }
        check(at - now <= SKEW && !revoking)
        if (out === waiting) check(status().ready)
        val peerBox = checkNotNull(target)
        check(out.string("destination") == peerBox.string("mailbox"))
        return SealedMail(id, at, expires, line.string("checkpoint").checkpoint(),
            peerBox.string("mailbox"), peerBox.string("access"), out.string("data"),
            line.opt("event") as? String, line.optString("roster", ""))
    }

    fun pendingPayload(now: Long): JSONObject? = automaticPending(now)?.let {
        JSONObject(checkNotNull(queued).getJSONObject("line").getJSONObject("content").toString())
    }

    fun matches(content: JSONObject): Boolean =
        sealedContentMatches(queued?.getJSONObject("line")?.getJSONObject("content"), content)

    fun discard(id: String) {
        for (key in listOf("outbox", "automaticOutbox")) {
            if (state.optJSONObject(key)?.getJSONObject("line")?.opt("id") == id) {
                state.remove(key)
                changed()
            }
        }
    }

    fun sent(id: String, now: Long) {
        val out = when (id) {
            pending(now)?.id -> waiting
            automaticPending(now)?.id -> queued
            else -> return
        }
        remember(checkNotNull(out).getJSONObject("line"))
        discard(id)
    }

    fun hasEvent(event: String): Boolean {
        val items = state.optJSONArray("events") ?: return false
        return (0 until items.length()).any { items.getJSONObject(it).opt("event") == event }
    }

    private fun remember(line: JSONObject) {
        val automatic = line.has("event")
        val key = if (automatic) "events" else "lines"
        val items = state.optJSONArray(key) ?: JSONArray().also { state.put(key, it) }
        if (automatic && hasEvent(line.string("event"))) return
        items.put(line)
        val rows = if (automatic) 256 else 100
        val bytes = if (automatic) 240_000 else 112_000
        while (items.length() > rows || items.toString().encodeToByteArray().size > bytes) items.remove(0)
        changed()
    }

    // Control the maximum retained size separately from SDK timeline receipts.
    fun filter(now: Long, includePending: Boolean = false, keep: (SealedLine) -> Boolean) {
        require(now > 0)
        prune(now)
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

    // The manual text reader may only filter its own lines. Automatic rows
    // use the ordinary timeline's deletion and local timer rules.
    fun prune(now: Long, includePending: Boolean = false, keep: ((SealedRow) -> Boolean)? = null) {
        require(now > 0)
        queued?.getJSONObject("line")?.let {
            if (it.long("expires") <= now || it.long("at") + SEVEN_DAYS <= now ||
                (includePending && keep?.invoke(it.sealedRow(pair.peer)) == false)) discard(it.string("id"))
        }
        val items = state.optJSONArray("events") ?: return
        for (i in items.length() - 1 downTo 0) {
            val row = items.getJSONObject(i)
            if (row.long("expires") <= now || keep?.invoke(row.sealedRow(pair.peer)) == false) {
                items.remove(i)
                changed()
            }
        }
    }

    fun rows(now: Long): List<SealedRow> {
        prune(now)
        val items = state.optJSONArray("events") ?: return emptyList()
        return (0 until items.length()).map { items.getJSONObject(it).sealedRow(pair.peer) }
    }

    // Consume only an established session. Never let a mailbox start a new pair
    // or choose the sender, the published signer, the trust root or the device.
    private fun decrypt(id: String, data: String, now: Long, roster: String): Pair<SealedKeys, JSONObject> {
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
        require(msg.opt("id") == id &&
            msg.opt("room") == pair.room && msg.opt("tag") == pair.tag && msg.opt("sender") == pair.peer &&
            msg.opt("recipient") == pair.owner && msg.opt("from") == checkNotNull(target).string("mailbox") &&
            msg.opt("to") == checkNotNull(source).string("mailbox") && at <= now + SKEW &&
            now - at <= SEVEN_DAYS + SKEW)
        val line = when (msg.opt("mode")) {
            SEALED_TEXT -> {
                require(msg.length() == 11 && roster.isEmpty() && status().ready)
                parseLine(id, msg.getJSONObject("content"), at, false, msg.string("checkpoint"))
            }
            SEALED_PAYLOAD -> {
                require(msg.length() == 13 && msg.opt("roster") == roster && status(roster).automaticReady)
                payload(id, msg.getJSONObject("content"), at, msg.string("checkpoint"), roster,
                    msg.string("reference"), false)
            }
            else -> error("Unsupported sealed payload")
        }
        return store to line
    }

    fun receive(response: JSONObject, now: Long, request: JSONObject,
        verifyCheckpoint: (String) -> Unit = {}): JSONObject? =
        receiveChecked(response, now, request, "", verifyCheckpoint)

    fun receiveChecked(response: JSONObject, now: Long, request: JSONObject, roster: String,
        verifyCheckpoint: (String) -> Unit): JSONObject? {
        require(now in 1..Long.MAX_VALUE - SKEW)
        val current = checkNotNull(poll(roster))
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
            val (store, line) = try { decrypt(id, data, now, roster) } catch (_: Exception) { continue }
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
