package com.vellivex.messenger

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64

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
