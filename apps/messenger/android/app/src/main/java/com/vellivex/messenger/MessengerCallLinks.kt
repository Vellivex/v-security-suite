package com.vellivex.messenger

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val CALL_LINK_PREFIX = "https://www.vellivex.com/invite#call/"
internal const val CALL_LINK_LIFETIME = 24 * 60 * 60 * 1000L
internal enum class CallLinkDuration(val caption: String, val millis: Long) {
    Short("15 minutes", 15 * 60_000L),
    Hour("1 hour", 60 * 60_000L),
    Day("24 hours", CALL_LINK_LIFETIME),
}

private val callLinkParts = Regex("""([0-9]{13})\.([A-Za-z0-9_-]{22})\.([A-Za-z0-9_-]{43})""")
private val callLinkEncoding = Base64.getUrlEncoder().withoutPadding()

// A link is a local lookup hint, never proof of identity or admission. The fragment does not
// disclose the Matrix room address, participant names, account IDs, media credentials or keys.
// Only the ordinary authenticated calling flow may admit a device and open its microphone.
internal class MessengerCallLink private constructor(
    val expiry: Long, private val nonce: String, private val reference: String,
) {
    fun resolve(rooms: List<MessengerRoom>, now: Long = System.currentTimeMillis()): MessengerRoom? {
        if (!current(now)) return null
        return rooms.singleOrNull { room ->
            room.permitsCallLink() && locator(room, expiry, nonce) == reference
        }
    }
    fun current(now: Long) = now >= 0L && expiry > now && expiry - now <= CALL_LINK_LIFETIME + 60_000
    override fun toString() = "MessengerCallLink(private)"

    companion object {
        fun parse(url: String): MessengerCallLink? {
            if (url.length > 160 || !url.startsWith(CALL_LINK_PREFIX)) return null
            val parts = callLinkParts.matchEntire(url.substring(CALL_LINK_PREFIX.length)) ?: return null
            val (whenText, nonce, reference) = parts.destructured
            if (whenText.startsWith('0')) return null
            val decoder = Base64.getUrlDecoder()
            for (text in listOf(nonce, reference)) {
                val bytes = runCatching { decoder.decode(text) }.getOrNull() ?: return null
                if (callLinkEncoding.encodeToString(bytes) != text) return null
            }
            return MessengerCallLink(whenText.toLong(), nonce, reference)
        }

        fun create(room: MessengerRoom, now: Long = System.currentTimeMillis(),
            duration: CallLinkDuration = CallLinkDuration.Day): String {
            require(room.permitsCallLink())
            require(now in 1_000_000_000_000L..(9_999_999_999_999L - duration.millis))
            val expiry = now + duration.millis
            val nonce = callLinkEncoding.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
            return "$CALL_LINK_PREFIX$expiry.$nonce.${locator(room, expiry, nonce)}"
        }

        private fun locator(room: MessengerRoom, expiry: Long, nonce: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun put(value: String) {
                hash.update(value.encodeToByteArray())
                hash.update(0.toByte())
            }
            put("com.vellivex.messenger.call-link.v1")
            put(expiry.toString())
            put(nonce)
            put(room.id)
            if (room.isGroup) room.members.sortedBy { it.userId }.forEach {
                put(it.userId)
                put(it.membershipEvent.orEmpty())
            }
            return callLinkEncoding.encodeToString(hash.digest())
        }
    }
}

internal fun MessengerRoom.permitsCallLink(): Boolean {
    if (!id.startsWith('!') || id.length !in 2..255 || membership != MessengerMembership.Joined ||
        !encrypted || !peerVerified || contactKeyChanged || selfNotes) return false
    if (!isGroup) return peerId != null && peerId.startsWith('@')
    return canReadHistory && members.size in 2..GROUP_MAX_MEMBERS &&
        members.all { it.verified && it.membership == MessengerMembership.Joined &&
            it.membershipEvent?.let { id -> id.startsWith('$') && id.length in 2..255 } == true } &&
        members.distinctBy { it.membershipEvent }.size == members.size &&
        members.distinctBy { it.userId }.size == members.size
}
