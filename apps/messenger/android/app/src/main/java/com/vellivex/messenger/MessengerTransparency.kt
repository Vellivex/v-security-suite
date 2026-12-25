// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.Ed25519Verify
import java.io.IOException
import java.net.CookieHandler
import java.net.URI
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal enum class TransparencyProblem { Invalid, Fork, Stale, Unavailable, Busy, Unsupported, Unconfirmed }
internal enum class TransparencyStatus { Missing, Revoked, Mismatch, Match }
// Pin an independently operated, verified public witness key at release time.
// This cannot be changed by a service response or a remote setting.
internal val RELEASE_WITNESS_PIN: String? = null

internal fun acceptableLogEntry(status: TransparencyStatus, witnessed: Boolean, requireWitness: Boolean): Boolean =
    when (status) {
        TransparencyStatus.Match -> !requireWitness || witnessed
        TransparencyStatus.Missing -> !requireWitness
        TransparencyStatus.Mismatch, TransparencyStatus.Revoked -> false
    }

internal class TransparencyFailure(val reason: TransparencyProblem) : Exception()

private const val ORIGIN = "messenger.vellivex.com/keys/v1"
private const val BASE = "https://messenger.vellivex.com/_synapse/client/vellivex/transparency/v1/"
private const val MAX_RESPONSE = 128 * 1024
private const val LEAF = 65
private const val MAX_LEAVES = 1024
private const val MAX_UPDATES = 32
private const val LIFE = 86400L
private const val SKEW = 300L
private val account = Regex("@vx_[0-9a-f]{32}:messenger[.]vellivex[.]com")
private val validName = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,199}")
private val zero = ByteArray(32)

private fun problem(reason: TransparencyProblem): Nothing = throw TransparencyFailure(reason)
private fun ensure(value: Boolean, reason: TransparencyProblem = TransparencyProblem.Invalid) {
    if (!value) problem(reason)
}

private fun hash(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
private fun decode(value: String): ByteArray {
    val raw = Base64.getDecoder().decode(value)
    ensure(b64(raw) == value)
    return raw
}

private inline fun <T> checked(block: () -> T): T = try {
    block()
} catch (failure: TransparencyFailure) {
    throw failure
} catch (_: IOException) {
    problem(TransparencyProblem.Unavailable)
} catch (_: GeneralSecurityException) {
    problem(TransparencyProblem.Invalid)
} catch (_: Exception) {
    problem(TransparencyProblem.Invalid)
}

private fun tag(userId: String): ByteArray {
    ensure(account.matches(userId), TransparencyProblem.Unsupported)
    return hash("Vellivex/Account/v1\u0000".encodeToByteArray() + userId.encodeToByteArray())
}

private fun commit(tag: ByteArray, master: String): ByteArray {
    ensure(master.length in 43..44)
    val raw = decode(if (master.length == 43) master + "=" else master)
    ensure(raw.size == 32 && !raw.contentEquals(zero))
    return hash("Vellivex/Master/v1\u0000".encodeToByteArray() + tag + raw)
}

private fun tree(raw: ByteArray, count: Int, start: Int = 0): ByteArray {
    if (count == 0) return hash(byteArrayOf())
    if (count == 1) return hash(byteArrayOf(0) + raw.copyOfRange(start * LEAF, (start + 1) * LEAF))
    val k = Integer.highestOneBit(count - 1)
    return hash(byteArrayOf(1) + tree(raw, k, start) + tree(raw, count - k, start + k))
}

private class VKey(val name: String, val key: ByteArray, val id: ByteArray) {
    fun matches(label: String, value: ByteArray) = label == name && id.contentEquals(value.copyOfRange(0, 4))
    fun verify(sig: ByteArray, message: String) {
        Ed25519Verify(key).verify(sig, message.encodeToByteArray(throwOnInvalidSequence = true))
    }

    companion object {
        fun parse(pin: String, kind: Int): VKey = checked {
            ensure(pin.length in 1..300)
            val fields = pin.split('+', limit = 3)
            ensure(fields.size == 3 && validName.matches(fields[0]))
            val data = decode(fields[2])
            ensure(data.size == 33 && data[0].toInt() == kind)
            val key = data.copyOfRange(1, 33)
            ensure(!key.contentEquals(zero))
            val id = hash((fields[0] + "\n").encodeToByteArray() + data).copyOf(4)
            ensure(id.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } == fields[1])
            VKey(fields[0], key, id)
        }
    }
}

private class Head(val size: Int, val root: ByteArray, val stamp: Long?)

private class Pins(logPin: String, witnessPin: String?) {
    private val log = VKey.parse(logPin, 1)
    private val witness = witnessPin?.let { VKey.parse(it, 4) }
    init {
        ensure(log.name == ORIGIN)
        ensure(witness == null || (witness.name != log.name && !witness.key.contentEquals(log.key)))
    }

    // C2SP tlog-checkpoint and tlog-cosignature. No unauditable extension lines.
    // Historic checkpoints authenticate their prefix. Only a current witness can attest freshness.
    fun verify(note: String, now: Long? = null): Head = checked {
        ensure(note.length in 1..32768 && note.endsWith('\n') && note.encodeToByteArray().size <= 32768)
        val lines = note.dropLast(1).split('\n', limit = 37)
        ensure(lines.size in 5..36 && lines[0] == ORIGIN && lines[3].isEmpty())
        val n = lines[1].toIntOrNull() ?: problem(TransparencyProblem.Invalid)
        ensure(n in 0..MAX_LEAVES && n.toString() == lines[1])
        val root = decode(lines[2])
        ensure(root.size == 32)
        val body = ORIGIN + "\n" + n + "\n" + lines[2] + "\n"
        var logged = false
        var stamp: Long? = null
        for (line in lines.drop(4)) {
            val part = line.split(' ', limit = 3)
            ensure(part.size == 3 && part[0] == "—" && validName.matches(part[1]))
            val bytes = decode(part[2])
            ensure(bytes.size > 4)
            if (log.matches(part[1], bytes)) {
                ensure(!logged && bytes.size == 68)
                log.verify(bytes.copyOfRange(4, 68), body)
                logged = true
            } else if (witness != null && witness.matches(part[1], bytes)) {
                ensure(stamp == null && bytes.size == 76)
                val seconds = java.nio.ByteBuffer.wrap(bytes, 4, 8).long
                ensure(seconds > 0)
                witness.verify(bytes.copyOfRange(12, 76), "cosignature/v1\ntime " + seconds + "\n" + body)
                stamp = seconds
            }
        }
        ensure(logged)
        if (witness != null && now != null) {
            ensure(stamp != null && stamp in (now - LIFE)..(now + SKEW), TransparencyProblem.Stale)
        }
        Head(n, root, stamp)
    }
}

internal class TransparencySnapshot private constructor(
    val checkpoint: String,
    val size: Int,
    val root: String,
    val witnessed: Boolean,
    private val pins: Pins,
    private val leaves: ByteArray,
    private val last: Map<String, ByteArray>,
) {
    // Compare a contact's signed note locally. An untrusted or malformed message must
    // never alone cause a persistent conflict. Only a verified divergent prefix can.
    fun requireConsistent(checkpoint: String) {
        val head = pins.verify(checkpoint)
        ensure(head.size <= size, TransparencyProblem.Stale)
        ensure(tree(leaves, head.size).contentEquals(head.root), TransparencyProblem.Fork)
    }

    fun status(userId: String, masterKey: String): TransparencyStatus = checked {
        val id = tag(userId)
        val expected = commit(id, masterKey)
        val latest = last[b64(id)]
        when {
            latest == null -> TransparencyStatus.Missing
            latest.contentEquals(zero) -> TransparencyStatus.Revoked
            MessageDigest.isEqual(latest, expected) -> TransparencyStatus.Match
            else -> TransparencyStatus.Mismatch
        }
    }

    internal fun withdrawn(user: String): Boolean = last[b64(tag(user))]?.contentEquals(zero) == true
    internal fun published(user: String): Boolean = last[b64(tag(user))]?.contentEquals(zero) == false
    override fun toString() = "TransparencySnapshot(redacted)"

    companion object {
        internal fun verify(logPin: String, witnessPin: String?, response: JSONObject, previous: String?,
            gossip: String?, now: Long): TransparencySnapshot = checked {
            val pins = Pins(logPin, witnessPin)
            ensure(response.length() == 2 && now > 0)
            val note = response.get("checkpoint") as String
            val head = pins.verify(note, now)
            val value = response.get("leaves") as String
            ensure(value.length <= MAX_RESPONSE)
            val raw = decode(value)
            ensure(raw.size == head.size * LEAF && tree(raw, head.size).contentEquals(head.root))
            val last = HashMap<String, ByteArray>()
            val counts = HashMap<String, Int>()
            repeat(head.size) { index ->
                val at = index * LEAF
                val kind = raw[at].toInt()
                val id = raw.copyOfRange(at + 1, at + 33)
                val digest = raw.copyOfRange(at + 33, at + LEAF)
                ensure(!id.contentEquals(zero))
                val key = b64(id)
                val before = last[key] ?: zero
                ensure((kind == 1 && !digest.contentEquals(zero) && !digest.contentEquals(before)) ||
                    (kind == 2 && digest.contentEquals(zero) && !before.contentEquals(zero)))
                val count = (counts[key] ?: 0) + 1
                ensure(count <= MAX_UPDATES && (kind == 2 || count < MAX_UPDATES))
                counts[key] = count
                last[key] = digest
            }
            ensure(head.size + last.values.count { !it.contentEquals(zero) } <= MAX_LEAVES)
            val next = TransparencySnapshot(note, head.size, b64(head.root), head.stamp != null, pins, raw, last)
            previous?.let { next.requireConsistent(it) }
            gossip?.let { next.requireConsistent(it) }
            next
        }
    }
}

internal enum class KeyLogWithdrawal { Inactive, Revoked, Conflict }

// Account-level opt-out must still work after the last contact leaves or is blocked.
// Verify and save the public view before authorising a change. A failed withdrawal can
// never reset an earlier conflict or silently replace the last trusted checkpoint.
internal fun withdrawAccountKey(
    owner: String, prior: String?, held: Boolean,
    read: (String?) -> TransparencySnapshot, withdraw: (String) -> TransparencySnapshot,
    save: (String, Boolean) -> Unit,
): KeyLogWithdrawal {
    ensure(account.matches(owner), TransparencyProblem.Unsupported)
    var trusted = prior
    try {
        val before = read(prior)
        prior?.let { before.requireConsistent(it) }
        if (!held || trusted == null) trusted = before.checkpoint
        save(checkNotNull(trusted), held)
        val active = before.published(owner)
        if (active) {
            val after = withdraw(before.checkpoint)
            after.requireConsistent(before.checkpoint)
            ensure(after.withdrawn(owner), TransparencyProblem.Unconfirmed)
            if (!held) save(after.checkpoint, false)
        }
        return when {
            held -> KeyLogWithdrawal.Conflict
            active -> KeyLogWithdrawal.Revoked
            else -> KeyLogWithdrawal.Inactive
        }
    } catch (failure: TransparencyFailure) {
        if (failure.reason == TransparencyProblem.Fork) trusted?.let { save(it, true) }
        throw failure
    }
}

internal class MessengerTransparency(
    private val logPin: String,
    private val witnessPin: String? = null,
) {
    init { Pins(logPin, witnessPin) }

    fun read(previous: String? = null, gossip: String? = null): TransparencySnapshot =
        verify(request("log", null), previous, gossip)

    fun publish(accessToken: String, owner: String, masterKey: String,
        previous: String? = null): TransparencySnapshot = checked {
        commit(tag(owner), masterKey)
        previous?.let { Pins(logPin, witnessPin).verify(it) }
        val view = verify(request("publish", accessToken), previous)
        ensure(view.status(owner, masterKey) == TransparencyStatus.Match, TransparencyProblem.Unconfirmed)
        view
    }

    fun revoke(accessToken: String, owner: String, previous: String? = null): TransparencySnapshot = checked {
        tag(owner)
        previous?.let { Pins(logPin, witnessPin).verify(it) }
        val view = verify(request("revoke", accessToken), previous)
        ensure(view.withdrawn(owner), TransparencyProblem.Unconfirmed)
        view
    }

    internal fun verify(response: JSONObject, previous: String? = null, gossip: String? = null,
        now: Long = System.currentTimeMillis() / 1000): TransparencySnapshot =
        TransparencySnapshot.verify(logPin, witnessPin, response, previous, gossip, now)

    // Only the two explicit self-service actions send a session token.
    // No user ID, room, peer, key, checkpoint or selector enters the body or URL.
    private fun request(operation: String, token: String?): JSONObject = checked {
        ensure(operation in setOf("log", "publish", "revoke") && (token == null) == (operation == "log"))
        ensure(token == null || (token.length in 1..4096 && token.all { it.code in 33..126 }))
        ensure(CookieHandler.getDefault() == null, TransparencyProblem.Unavailable)
        val conn = URI(BASE + operation).toURL().openConnection() as HttpsURLConnection
        try {
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Cache-Control", "no-store")
            conn.setRequestProperty("Accept", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token)
            conn.setFixedLengthStreamingMode(2)
            conn.outputStream.use { it.write("{}".encodeToByteArray()) }
            when (conn.responseCode) {
                200 -> Unit
                404, 405 -> problem(TransparencyProblem.Unsupported)
                409 -> problem(TransparencyProblem.Unconfirmed)
                429 -> problem(TransparencyProblem.Busy)
                else -> problem(TransparencyProblem.Unavailable)
            }
            ensure(conn.contentType?.substringBefore(';')?.trim()?.equals("application/json", true) == true)
            val bytes = ByteArray(MAX_RESPONSE + 1)
            var n = 0
            conn.inputStream.use { input ->
                while (n < bytes.size) {
                    val added = input.read(bytes, n, bytes.size - n)
                    if (added == -1) break
                    ensure(added > 0)
                    n += added
                }
            }
            ensure(n in 1..MAX_RESPONSE)
            JSONObject(bytes.decodeToString(0, n, throwOnInvalidSequence = true))
        } finally {
            conn.disconnect()
        }
    }
}
