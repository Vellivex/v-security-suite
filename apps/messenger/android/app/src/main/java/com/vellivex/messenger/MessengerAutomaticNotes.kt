// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.AesGcmJce
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal const val AUTOMATIC_NOTE_FIELD = "com.vellivex.automatic.note.v1"
private const val NOTE_LIMIT = 36_000

internal class AutomaticNoteIdentity internal constructor(val tag: String) {
    override fun toString() = "AutomaticNoteIdentity(private)"
}

internal fun automaticNotesRoom(room: String) = "automatic-notes/" + protectedDigest(room)

// The caller checks the SDK's current verified master on both sides of the
// authenticated device query. This key is specific to one local installation.
internal fun checkedAutomaticNotes(owner: String, room: String, device: String, master: String,
    devices: List<SafetyDevice>): AutomaticNoteIdentity {
    require(matrixUserId(owner) == owner && room.startsWith('!') && room.length in 2..512 &&
        room.none { it.isISOControl() } && device.length in 1..256 && device.all { it.code in 33..126 })
    val only = devices.single()
    require(only.id == device && only.current)
    require(master.length in 43..44)
    val key = Base64.getDecoder().decode(master)
    val canonical = Base64.getEncoder().withoutPadding().encodeToString(key)
    require(key.size == 32 && canonical == master.removeSuffix("="))
    return AutomaticNoteIdentity(protectedDigest(
        JSONArray(listOf(AUTOMATIC_NOTE_FIELD,owner,room,device,canonical)).toString()))
}

// There is no remote key exchange for a sole user on a single device. Tink
// generates a fresh GCM nonce per event. The only persistent copy of this AES
// key is inside the account's Android Keystore protected record.
internal class AutomaticNotes private constructor(val identity: AutomaticNoteIdentity, private val secret: ByteArray) {
    private val aad = (AUTOMATIC_NOTE_FIELD + "\n" + identity.tag).encodeToByteArray()
    private var closed = false
    init { require(secret.size == 32) }
    override fun toString() = "AutomaticNotes(private)"

    fun close() {
        closed = true
        secret.fill(0)
    }

    fun save(): ByteArray {
        check(!closed)
        return aad + secret
    }

    fun seal(content: JSONObject, now: Long, expires: Long): JSONObject {
        check(!closed)
        require(now > 0 && expires > now && content.toString().encodeToByteArray().size <= AUTOMATIC_MAX_CONTENT)
        val clear = JSONObject().put("expires",expires).put("content",content).toString().encodeToByteArray()
        val encrypted = try { AesGcmJce(secret).encrypt(clear,aad) } finally { clear.fill(0) }
        val data = Base64.getEncoder().encodeToString(encrypted)
        require(data.length <= NOTE_LIMIT)
        return JSONObject().put("msgtype","m.text").put("body",AUTOMATIC_NOTICE)
            .put(AUTOMATIC_NOTE_FIELD,data)
    }

    fun open(content: JSONObject, now: Long): JSONObject? {
        if (closed || now <= 0 || content.length() != 3 || content.opt("msgtype") != "m.text" ||
            content.opt("body") != AUTOMATIC_NOTICE) return null
        val data = content.opt(AUTOMATIC_NOTE_FIELD) as? String ?: return null
        if (data.length !in 1..NOTE_LIMIT) return null
        return try {
            val encrypted = Base64.getDecoder().decode(data)
            require(Base64.getEncoder().encodeToString(encrypted) == data)
            val clear = AesGcmJce(secret).decrypt(encrypted,aad)
            val message = try { JSONObject(clear.decodeToString(throwOnInvalidSequence = true)) }
                finally { clear.fill(0) }
            val expires = message.get("expires")
            require(message.length() == 2 && (expires is Long || expires is Int))
            if ((expires as Number).toLong() <= now) return null
            message.getJSONObject("content").takeIf {
                it.toString().encodeToByteArray().size <= AUTOMATIC_MAX_CONTENT
            }
        } catch (_: Exception) { null }
    }

    companion object {
        fun start(identity: AutomaticNoteIdentity): AutomaticNotes =
            AutomaticNotes(identity,ByteArray(32).also(SecureRandom()::nextBytes))

        fun open(identity: AutomaticNoteIdentity, bytes: ByteArray): AutomaticNotes {
            val aad = (AUTOMATIC_NOTE_FIELD + "\n" + identity.tag).encodeToByteArray()
            require(bytes.size == aad.size + 32 && bytes.copyOf(aad.size).contentEquals(aad))
            return AutomaticNotes(identity,bytes.copyOfRange(aad.size,bytes.size))
        }
    }
}
