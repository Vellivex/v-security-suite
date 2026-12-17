package com.vellivex.messenger

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

/** Used for UI invalidation only, including a second unverified-to-unverified key change. */
class ContactKeyRevision internal constructor(key: String) {
    private val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
    override fun equals(other: Any?) = other is ContactKeyRevision && MessageDigest.isEqual(digest, other.digest)
    override fun hashCode() = digest.contentHashCode()
    override fun toString() = "ContactKeyRevision(redacted)"
}

/**
 * A display fingerprint of two SDK public identities. A match has no side effects:
 * cross-signing and SAS verification remain entirely with the Matrix SDK.
 * Do not export user IDs, signing keys or verification session data to a QR code.
 */
internal class MessengerContactCode private constructor(
    val digits: String,
    private val side: Int,
) {
    val display = digits.chunked(16).joinToString("\n") { it.chunked(4).joinToString(" ") }
    val qr get() = "$PREFIX$side/$digits"

    fun check(scanned: String?, latest: MessengerContactCode?): ContactCodeResult = when {
        latest?.qr != qr -> ContactCodeResult.Stale
        scanned == qr -> ContactCodeResult.Own
        scanned == "$PREFIX${1 - side}/$digits" -> ContactCodeResult.Match
        scanned == null || scanned.length != qr.length || !pattern.matches(scanned) -> ContactCodeResult.Invalid
        else -> ContactCodeResult.Mismatch
    }

    override fun toString() = "MessengerContactCode(redacted)"

    companion object {
        private const val PREFIX = "VELLIVEX:CONTACT:1/"
        private val pattern = Regex(Regex.escape(PREFIX) + "[01]/[0-9A-F]{64}")
        private const val HEX = "0123456789ABCDEF"

        private fun publicKey(s: String): ByteArray {
            require(s.length in 43..44)
            val key = Base64.getDecoder().decode(s)
            require(key.size == 32 && Base64.getEncoder().withoutPadding().encodeToString(key) == s.removeSuffix("="))
            return key
        }

        fun from(owner: String, ownKey: String, peer: String, peerKey: String): MessengerContactCode {
            require(owner != peer && owner.isNotBlank() && peer.isNotBlank())
            val a = publicKey(ownKey)
            val b = publicKey(peerKey)
            require(!MessageDigest.isEqual(a, b))
            val identities = listOf(owner to a, peer to b).sortedBy { it.first }
            val input = ByteArrayOutputStream()
            DataOutputStream(input).use { buffer ->
                buffer.write(PREFIX.encodeToByteArray())
                identities.forEach { (id, key) ->
                    val bytes = id.encodeToByteArray(throwOnInvalidSequence = true)
                    require(bytes.size in 1..255)
                    buffer.writeInt(bytes.size)
                    buffer.write(bytes)
                    buffer.write(key)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            val hex = buildString {
                digest.forEach { byte ->
                    append(HEX[byte.toInt() ushr 4 and 15])
                    append(HEX[byte.toInt() and 15])
                }
            }
            return MessengerContactCode(hex, if (identities.first().first == owner) 0 else 1)
        }
    }
}

internal enum class ContactCodeResult { Match, Mismatch, Stale, Own, Invalid }

// A saved comparison can restrict SDK trust, never grant it.
enum class ContactComparison {
    None, Same, Changed, Unavailable, Disagreement;
    val requiresCheck: Boolean get() = this == Changed || this == Unavailable || this == Disagreement
}

// Only a transient failure on the open direct chat may recover automatically.
// An observed key change or disagreement requires a manual comparison.
internal fun MessengerRoom.retrySavedComparison(
    selected: String?, online: Boolean, saved: Boolean, held: ContactComparison?, blocked: Boolean,
): Boolean = id == selected && online && saved && !blocked && peerId != null && !isGroup && !selfNotes &&
    membership == MessengerMembership.Joined && encrypted && !contactKeyChanged &&
    contactComparison == ContactComparison.Unavailable && held == ContactComparison.Unavailable

internal class ComparedContactCodes private constructor(private val records: Map<String, String>) {
    constructor() : this(emptyMap())

    operator fun contains(peer: String) = peer in records

    fun compare(peer: String, current: MessengerContactCode?, hold: ContactComparison? = null): ContactComparison {
        val expected = records[peer] ?: return ContactComparison.None
        return when {
            current == null -> ContactComparison.Unavailable
            current.digits != expected -> ContactComparison.Changed
            hold?.requiresCheck == true -> hold
            else -> ContactComparison.Same
        }
    }

    fun remember(peer: String, displayed: MessengerContactCode, checked: MessengerContactCode?): ComparedContactCodes {
        require(matrixUserId(peer) == peer && checked?.qr == displayed.qr)
        return ComparedContactCodes(records + (peer to displayed.digits))
    }

    fun encode() = JSONObject().also { json -> records.forEach { (id, hash) -> json.put(id, hash) } }
        .toString().encodeToByteArray()

    fun sameRecords(other: ComparedContactCodes) = records == other.records
    override fun toString() = "ComparedContactCodes(redacted)"

    companion object {
        private val validDigest = Regex("[0-9A-F]{64}")
        fun decode(clear: ByteArray): ComparedContactCodes {
            val input = JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
            val values = input.keys().asSequence().associateWith { peer ->
                require(matrixUserId(peer) == peer)
                (input.get(peer) as String).also { require(validDigest.matches(it)) }
            }
            return ComparedContactCodes(values)
        }
    }
}

// A server reply can veto a stale SDK result. It cannot establish trust or replace an SDK key.
// Require one well-formed master key per requested identity, never a device or self-signing key.
internal fun directoryContactCode(owner: String, peer: String, reply: JSONObject): MessengerContactCode {
    require(matrixUserId(owner) == owner && matrixUserId(peer) == peer && owner != peer)
    if (reply.has("failures")) require(reply.getJSONObject("failures").length() == 0)
    val masters = reply.getJSONObject("master_keys")
    require(masters.length() == 2)
    fun master(id: String): String {
        val record = masters.getJSONObject(id)
        require(record.get("user_id") == id)
        val usage = record.getJSONArray("usage")
        require(usage.length() == 1 && usage.get(0) == "master")
        val keys = record.getJSONObject("keys")
        require(keys.length() == 1)
        val label = keys.keys().next()
        val value = keys.get(label) as String
        require(label == "ed25519:${value.removeSuffix("=")}")
        return value
    }
    return MessengerContactCode.from(owner, master(owner), peer, master(peer))
}
