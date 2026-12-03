package com.vellivex.messenger

import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

internal const val RELAY_TTL = 24L * 60 * 60 * 1_000
internal const val RELAY_HOPS = 3
internal const val RELAY_CAPACITY = 12
internal const val RELAY_WIRE_LIMIT = 26 * 1024

/** Only sealed VCMESSAGE2 envelopes enter custody. The offline Vault verifies their signatures and decrypts. */
internal class RelayParcel private constructor(
    val id: String, val recipient: String, val expiresAt: Long, val remaining: Int, val sealed: String,
) {
    fun wire(): String = "VXRELAY1\n$expiresAt\n$remaining\n$sealed"
    fun onward(now: Long): String {
        require(now < expiresAt && remaining > 0)
        return "VXRELAY1\n$expiresAt\n${remaining - 1}\n$sealed"
    }
    fun shorten(other: RelayParcel) = RelayParcel(id, recipient, minOf(expiresAt, other.expiresAt),
        minOf(remaining, other.remaining), sealed)
    override fun toString() = "Sealed relay package"

    companion object {
        private val fields = listOf("type", "id", "from", "to", "iv", "wrapped", "cipher", "signature")
        fun originate(input: String, now: Long) = parseBody(input, Math.addExact(now, RELAY_TTL), RELAY_HOPS)
        fun parse(wire: String, now: Long): RelayParcel = parseRecord(wire).also {
            require(it.expiresAt > now && it.expiresAt - now <= RELAY_TTL && it.remaining < RELAY_HOPS)
        }
        fun parseRecord(wire: String): RelayParcel {
            require(wire.length in 1..RELAY_WIRE_LIMIT && wire.encodeToByteArray().size <= RELAY_WIRE_LIMIT)
            val parts = wire.split('\n', limit = 4)
            require(parts.size == 4 && parts[0] == "VXRELAY1" && parts[1].matches(Regex("[1-9][0-9]{0,14}")) &&
                parts[2].matches(Regex("[0-3]")))
            return parseBody(parts[3], parts[1].toLong(), parts[2].toInt())
        }
        private fun parseBody(input: String, expires: Long, remaining: Int): RelayParcel {
            require(MessengerCipherRelay.isPackage(input))
            val contents = JSONObject(input)
            require(contents.getString("type") == "VCMESSAGE2")
            val digest = MessageDigest.getInstance("SHA-256")
            val canonical = JSONObject()
            for (field in fields) {
                val value = contents.getString(field)
                canonical.put(field, value)
                digest.update(value.toByteArray(Charsets.US_ASCII))
                digest.update(0.toByte())
            }
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
            // The signed recipient address is public metadata. Authenticity is checked at the Vault.
            return RelayParcel(key, contents.getString("to"), expires, remaining, canonical.toString())
        }
    }
}

/** Bounded custody and tombstones survive session changes. A duplicate cannot renew local lifetime or hops. */
internal class RelayLedger(val held: MutableList<RelayParcel> = mutableListOf(),
    val removed: MutableMap<String, Long> = mutableMapOf(), var latestClock: Long = 0L,
    var elapsedAnchor: Long = -1, var bootAnchor: Int = -1) {
    fun advance(now: Long): Boolean {
        require(now >= latestClock - 60_000) { "Check this phone’s date and time before using relay." }
        val current = maxOf(now, latestClock)
        latestClock = current
        val expired = held.removeAll { it.expiresAt <= current }
        return removed.entries.removeAll { it.value <= current } || expired
    }
    fun keep(parcel: RelayParcel, now: Long): Boolean {
        advance(now)
        require(parcel.expiresAt > latestClock && parcel.expiresAt - latestClock <= RELAY_TTL)
        require(parcel.id !in removed) { "This package was removed on this phone." }
        val index = held.indexOfFirst { it.id == parcel.id }
        if (index >= 0) {
            held[index] = held[index].shorten(parcel)
            return false
        }
        require(held.size < RELAY_CAPACITY && held.size + removed.size < 64) { "Relay storage is full." }
        held.add(parcel)
        return true
    }
    fun remove(id: String) {
        val parcel = held.firstOrNull { it.id == id } ?: return
        removed[parcel.id] = parcel.expiresAt
        held.remove(parcel)
    }
}
