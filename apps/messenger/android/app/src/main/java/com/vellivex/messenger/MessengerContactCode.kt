package com.vellivex.messenger

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

/** Used only to invalidate prior work on key changes, never to authorise a replacement. */
class ContactKeyRevision internal constructor(key: String) {
    private val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
    override fun equals(other: Any?) = other is ContactKeyRevision && MessageDigest.isEqual(digest, other.digest)
    override fun hashCode() = digest.contentHashCode()
    internal fun localReference(): String = Base64.getEncoder().withoutPadding().encodeToString(digest)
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
        scanned == null || !isContactQr(scanned) -> ContactCodeResult.Invalid
        else -> ContactCodeResult.Mismatch
    }

    override fun toString() = "MessengerContactCode(redacted)"

    companion object {
        private const val PREFIX = "VELLIVEX:CONTACT:1/"
        private val pattern = Regex(Regex.escape(PREFIX) + "[01]/[0-9A-F]{64}")
        private const val HEX = "0123456789ABCDEF"

        // Ignore unrelated QR codes on the camera preview. In particular, never open a link.
        fun isContactQr(value: String): Boolean = value.length == PREFIX.length + 66 && pattern.matches(value)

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

internal fun ContactComparison.invalidatesContactReview(start: ContactComparison): Boolean =
    requiresCheck && this != start

// A saved comparison never doubles as verification of a new contact.
internal fun MessengerRoom.contactCheckLabel(): String = when {
    contactComparison == ContactComparison.Changed -> "Contact code changed"
    contactComparison == ContactComparison.Disagreement -> "Contact keys disagree"
    contactComparison == ContactComparison.Unavailable -> "Key check unavailable"
    contactKeyChanged -> "Contact key changed"
    !peerVerified -> "Contact not verified"
    firstContact && contactComparison == ContactComparison.Same -> "Saved code matches"
    firstContact -> "Identity not confirmed"
    contactComparison == ContactComparison.Same -> "Verified · Saved code matches"
    automaticContactCheck -> "Verified · Checked locally"
    else -> "Contact verified"
}

// Tie a pending direct send to the verified recipient the user reviewed. A matching
// room ID alone does not cover a new, separately verified key for the same account.
internal fun MessengerRoom.sameVerifiedContact(current: MessengerRoom): Boolean {
    val peer = peerId ?: return false
    return contactKeyRevision != null && contactKeyRevision == current.contactKeyRevision &&
        matchesVerifiedDirect(id, peer) && current.matchesVerifiedDirect(id, peer)
}

internal fun MessengerRoom.matchesVerifiedDirect(room: String, peer: String): Boolean =
    id == room && !isGroup && !selfNotes && peerId == peer && membership == MessengerMembership.Joined &&
        encrypted && peerVerified && !contactKeyChanged && !contactComparison.requiresCheck

// Recheck the exact room and account even when a notification was already displayed.
internal fun MessengerRoom.permitsVerifiedDirectCall(room: String, peer: String): Boolean =
    matchesVerifiedDirect(room, peer)

internal fun MessengerState.permitsIncomingAnswer(invite: MessengerCallInvite): Boolean =
    userId == invite.callee && recovery == MessengerRecovery.Ready &&
        rooms.any { it.permitsVerifiedDirectCall(invite.roomId, invite.caller) }

// Only a transient failure on the open direct chat may recover automatically.
// An observed key change or disagreement requires a manual comparison.
internal fun MessengerRoom.retrySavedComparison(
    selected: String?, online: Boolean, saved: Boolean, held: ContactComparison?, blocked: Boolean,
): Boolean = id == selected && online && saved && !blocked && peerId != null && !isGroup && !selfNotes &&
    membership == MessengerMembership.Joined && encrypted && !contactKeyChanged &&
    contactComparison == ContactComparison.Unavailable && held == ContactComparison.Unavailable

internal class ComparedContactCodes private constructor(private val records: Map<String, Entry>) {
    private data class Entry(val digest: String, val warning: ContactComparison? = null,
        val automatic: Boolean = false, val replaced: List<String> = emptyList()) {
        override fun toString() = "Entry(redacted)"
    }
    constructor() : this(emptyMap())

    operator fun contains(peer: String) = peer in records

    fun automatic(peer: String) = records[peer]?.automatic == true
    // Neither enrolment nor a warning constitutes consent to make a directory request.
    fun permitsDirectoryRefresh(peer: String) = records[peer]?.let { !it.automatic && it.warning == null } == true

    // 'current' must be the result of checking this pair against both current
    // SDK identities. Never use a cached room label or a server response here.
    fun explicitlyCompared(peer: String, current: ContactComparison, hold: ContactComparison?,
        interrupted: Boolean): Boolean =
        !interrupted && hold == null && current == ContactComparison.Same && permitsDirectoryRefresh(peer)

    // A null result means both public keys still need checking. A trusted peer
    // cannot stand in for a verified local session, even with an existing record.
    fun beforeLocalCheck(peer: String, sessionVerified: Boolean, verifiedDirect: Boolean,
        hold: ContactComparison?): ContactComparison? {
        val saved = records[peer]
        if (!sessionVerified) return saved?.warning ?: hold?.takeIf {
            it == ContactComparison.Changed || it == ContactComparison.Disagreement
        } ?: ContactComparison.Unavailable
        if (saved == null && (hold != null || !verifiedDirect)) return hold ?: ContactComparison.None
        return null
    }

    // This is an additional continuity restriction on an existing SDK verification.
    // It must not authorise a contact, replace a pin or release an existing warning.
    fun observeVerified(peer: String, code: MessengerContactCode?, trustedPair: Boolean,
        hold: ContactComparison?): ComparedContactCodes {
        if (!trustedPair || hold != null || code == null || peer in records) return this
        require(matrixUserId(peer) == peer)
        return ComparedContactCodes(records + (peer to Entry(code.digits, automatic = true)))
    }

    fun compare(peer: String, current: MessengerContactCode?, hold: ContactComparison? = null): ContactComparison {
        val expected = records[peer] ?: return ContactComparison.None
        return when {
            current != null && current.digits != expected.digest -> ContactComparison.Changed
            expected.warning != null -> expected.warning
            current == null -> ContactComparison.Unavailable
            hold?.requiresCheck == true -> hold
            else -> ContactComparison.Same
        }
    }

    // A confirmed problem always requires a new manual check, regardless of enrolment.
    // An offline lookup is recoverable. A conflicting result must survive a return to
    // the old key, a subsequent matching lookup and a restart until explicit comparison.
    fun flag(peer: String, problem: ContactComparison) = flagAll(setOf(peer), problem)

    // Each enrolled comparison binds both people. A different local master key
    // affects every existing pair, even if its room is absent from this sync.
    fun accountChanged(): ComparedContactCodes = flagAll(records.keys, ContactComparison.Changed)

    fun flagAll(peers: Set<String>, problem: ContactComparison): ComparedContactCodes {
        require(problem == ContactComparison.Changed || problem == ContactComparison.Disagreement)
        val changes = peers.mapNotNull { peer ->
            val saved = records[peer]?.takeIf { it.warning == null } ?: return@mapNotNull null
            peer to saved.copy(warning = problem, automatic = false)
        }
        return if (changes.isEmpty()) this else ComparedContactCodes(records + changes)
    }

    // Retain only distinct pair fingerprints that used to be pinned. No timestamps,
    // raw master keys, network requests or history of unverified directory responses.
    fun revisited(peer: String, code: MessengerContactCode): Boolean =
        records[peer]?.replaced?.contains(code.digits) == true

    fun remember(peer: String, displayed: MessengerContactCode, checked: MessengerContactCode?,
        acceptReturn: Boolean = false): ComparedContactCodes {
        require(matrixUserId(peer) == peer && checked?.qr == displayed.qr)
        require(acceptReturn == revisited(peer, displayed))
        val old = records[peer]
        val history = if (old == null) emptyList() else
            (listOf(old.digest) + old.replaced).filterNot { it == displayed.digits }.take(MAX_HISTORY)
        return ComparedContactCodes(records + (peer to Entry(displayed.digits, replaced = history)))
    }

    // Keep the original digest-only form for ordinary entries. Older readers reject
    // a flagged entry as unreadable instead of treating it as an unchecked contact.
    fun encode() = JSONObject().also { json ->
        records.forEach { (id, saved) ->
            val warning = saved.warning
            if (saved.replaced.isNotEmpty()) json.put(id, JSONObject().put("digest", saved.digest)
                .put("replaced", org.json.JSONArray(saved.replaced)).put("warning", warning?.name ?: "None"))
            else if (saved.automatic) json.put(id, JSONObject().put("digest", saved.digest).put("automatic", true))
            else if (warning == null) json.put(id, saved.digest)
            else json.put(id, JSONObject().put("digest", saved.digest).put("warning", warning.name))
        }
    }.toString().encodeToByteArray()

    fun sameRecords(other: ComparedContactCodes) = records == other.records
    override fun toString() = "ComparedContactCodes(redacted)"

    companion object {
        private const val MAX_HISTORY = 8
        private val validDigest = Regex("[0-9A-F]{64}")
        fun decode(clear: ByteArray): ComparedContactCodes {
            val input = JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
            val values = input.keys().asSequence().associateWith { peer ->
                require(matrixUserId(peer) == peer)
                val entry = when (val value = input.get(peer)) {
                    is String -> Entry(value)
                    is JSONObject -> {
                        val past = if (value.has("replaced")) {
                            require(value.length() == 3 && value.has("warning"))
                            val array = value.getJSONArray("replaced")
                            require(array.length() in 1..MAX_HISTORY)
                            List(array.length()) { array.get(it) as String }.also { list ->
                                require(list.distinct().size == list.size &&
                                    list.all { validDigest.matches(it) && it != value.get("digest") })
                            }
                        } else {
                            require(value.length() == 2)
                            emptyList()
                        }
                        if (value.has("automatic")) {
                            require(past.isEmpty() && value.get("automatic") == true)
                            Entry(value.get("digest") as String, automatic = true)
                        } else {
                            val warning = when (value.get("warning")) {
                                "None" -> { require(past.isNotEmpty()); null }
                                "Changed" -> ContactComparison.Changed
                                "Disagreement" -> ContactComparison.Disagreement
                                else -> throw IllegalArgumentException("Invalid contact warning")
                            }
                            Entry(value.get("digest") as String, warning, replaced = past)
                        }
                    }
                    else -> throw IllegalArgumentException("Invalid saved comparison")
                }
                entry.also { require(validDigest.matches(it.digest)) }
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
