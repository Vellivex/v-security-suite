package com.vellivex.messenger

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/** VVAULT v1, interoperable with apps/vault/crypto.js, including the original UTF-8 passphrase. */
internal object MessengerVVault {
    const val MAX_INPUT = 200_000
    const val MAX_PLAINTEXT = 128 * 1024
    private const val ITERATIONS = 600_000
    private val aad = "VVAULT:1:PBKDF2-SHA256:600000:AES-256-GCM".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    private data class Parts(val salt: ByteArray, val iv: ByteArray, val ciphertext: ByteArray)

    private fun decode(value: String, size: IntRange): ByteArray {
        require(value.length <= (size.last + 2) / 3 * 4)
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size in size && Base64.getEncoder().encodeToString(bytes) == value)
        return bytes
    }

    private fun parse(text: String): Parts {
        require(text.length in 1..MAX_INPUT)
        val fields = mutableMapOf<String, String>()
        JsonReader(StringReader(text)).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                val name = r.nextName()
                require(name !in fields && fields.size < 8)
                val type = when (name) {
                    "version", "iterations" -> JsonToken.NUMBER
                    "format", "kdf", "cipher", "salt", "iv", "ciphertext" -> JsonToken.STRING
                    else -> error("Unknown field")
                }
                require(r.peek() == type)
                fields[name] = r.nextString()
            }
            r.endObject()
            require(r.peek() == JsonToken.END_DOCUMENT)
        }
        require(fields.size == 8 && fields["format"] == "VVAULT" && fields["kdf"] == "PBKDF2-SHA256" &&
            fields["cipher"] == "AES-256-GCM" && fields["version"]?.toBigDecimal()?.compareTo(java.math.BigDecimal.ONE) == 0 &&
            fields["iterations"]?.toBigDecimal()?.compareTo(ITERATIONS.toBigDecimal()) == 0)
        return Parts(decode(fields.getValue("salt"), 16..16), decode(fields.getValue("iv"), 12..12),
            decode(fields.getValue("ciphertext"), 16..MAX_PLAINTEXT + 16))
    }

    fun validate(text: String) { parse(text) }

    fun isChatPackage(text: String): Boolean = text.length <= MessengerCipherRelay.LIMIT &&
        text.trimStart().startsWith("{") && text.contains("VVAULT") &&
        text.toByteArray(Charsets.UTF_8).size <= MessengerCipherRelay.LIMIT &&
        try { validate(text); true } catch (_: Exception) { false }

    private fun crypt(mode: Int, data: ByteArray, passphrase: String, salt: ByteArray, iv: ByteArray): ByteArray {
        require(passphrase.length <= 1024 && Charsets.UTF_8.newEncoder().canEncode(passphrase))
        val chars = passphrase.toCharArray()
        val spec = try { PBEKeySpec(chars, salt, ITERATIONS, 256) } finally { chars.fill('\u0000') }
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD(aad)
                doFinal(data)
            }
        } finally { key.fill(0) }
    }

    fun encrypt(text: String, passphrase: String): String {
        require(text.length in 1..MAX_PLAINTEXT && passphrase.length in 14..1024)
        require(Charsets.UTF_8.newEncoder().canEncode(CharBuffer.wrap(text)))
        val bytes = text.toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16)
        val iv = ByteArray(12)
        val ciphertext = try {
            require(bytes.size <= MAX_PLAINTEXT)
            random.nextBytes(salt)
            random.nextBytes(iv)
            crypt(Cipher.ENCRYPT_MODE, bytes, passphrase, salt, iv)
        } finally { bytes.fill(0) }
        val b64 = Base64.getEncoder()
        return JSONObject().put("format", "VVAULT").put("version", 1)
            .put("kdf", "PBKDF2-SHA256").put("iterations", ITERATIONS).put("cipher", "AES-256-GCM")
            .put("salt", b64.encodeToString(salt)).put("iv", b64.encodeToString(iv))
            .put("ciphertext", b64.encodeToString(ciphertext)).toString()
    }

    fun decrypt(text: String, passphrase: String): String {
        val packet = parse(text)
        val bytes = crypt(Cipher.DECRYPT_MODE, packet.ciphertext, passphrase, packet.salt, packet.iv)
        return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() } finally { bytes.fill(0) }
    }
}

internal fun messengerTransferName(text: String): String? = when {
    MessengerCipherRelay.isPackage(text) -> "V Cipher package"
    MessengerVVault.isChatPackage(text) -> "VVault package"
    else -> null
}
