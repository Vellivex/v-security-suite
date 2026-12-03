package com.vellivex.messenger

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/** Browser V Cipher wire formats. The courier checks structure; the Vault authenticates the sender. */
internal object MessengerCipherRelay {
    const val LIMIT = 24576
    private const val CHUNK = 360
    class Package(val text: String, val isCard: Boolean, val frames: List<String>) {
        override fun toString() = "V Cipher transfer"
    }

    fun isPackage(text: String): Boolean {
        if (text.length !in 1..LIMIT || !text.trimStart().startsWith("{") ||
            (!text.contains("VCMESSAGE2") && !text.contains("PLCONTACT1"))) return false
        return try { validate(text); true } catch (_: Exception) { false }
    }

    private fun validate(input: String): Boolean {
        require(input.length in 1..LIMIT && input.encodeToByteArray().size <= LIMIT)
        val text = input.trim(' ', '\r', '\n', '\t')
        val bytes = text.encodeToByteArray()
        require(bytes.size in 1..LIMIT)
        val obj = JsonReader(StringReader(text)).use {
            val fields = readObject(it, 0)
            require(it.peek() == JsonToken.END_DOCUMENT)
            fields
        }
        return when (obj["type"]) {
            "PLCONTACT1" -> {
                require(obj.keys == setOf("type", "enc", "sig") && text.length <= 5000)
                checkPublicKeys(obj["enc"], obj["sig"])
                true
            }
            "VCMESSAGE2" -> {
                require(obj.keys == setOf("type", "id", "from", "to", "iv", "wrapped", "cipher", "signature"))
                require((obj["id"] as? String)?.matches(Regex("[a-f0-9]{32}")) == true)
                for ((key, range) in mapOf("from" to 32..32, "to" to 32..32, "iv" to 12..12,
                    "wrapped" to 384..384, "cipher" to 16..6000, "signature" to 64..64)) {
                    decode(obj[key], range)
                }
                false
            }
            else -> error("Only encrypted V Cipher messages and public contact cards are accepted.")
        }
    }

    fun inspect(input: String): Package {
        val card = validate(input)
        val text = input.trim(' ', '\r', '\n', '\t')
        val bytes = text.encodeToByteArray()
        val parts = Base64.getEncoder().encodeToString(bytes).chunked(CHUNK)
        val digest = sha256(bytes)
        return Package(text, card, parts.mapIndexed { index, part -> "VCQR1|$digest|${parts.size}|$index|$part" })
    }

    private fun readObject(reader: JsonReader, depth: Int): Map<String, Any> {
        require(depth <= 1)
        val fields = mutableMapOf<String, Any>()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(key !in fields && fields.size < 8)
            fields[key] = when (reader.peek()) {
                JsonToken.STRING -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.BEGIN_OBJECT -> readObject(reader, depth + 1)
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    require(reader.peek() == JsonToken.STRING)
                    val item = reader.nextString()
                    reader.endArray()
                    listOf(item)
                }
                else -> error("Unexpected V Cipher field")
            }
        }
        reader.endObject()
        return fields
    }

    private fun decode(value: Any?, length: IntRange, url: Boolean = false): ByteArray {
        require(value is String)
        val decoder = if (url) Base64.getUrlDecoder() else Base64.getDecoder()
        val encoder = if (url) Base64.getUrlEncoder().withoutPadding() else Base64.getEncoder()
        val bytes = decoder.decode(value)
        require(bytes.size in length && encoder.encodeToString(bytes) == value)
        return bytes
    }

    private fun checkPublicKeys(enc: Any?, sig: Any?) {
        require(enc is Map<*, *> && sig is Map<*, *>)
        require(enc.keys == setOf("kty", "n", "e", "alg", "ext", "key_ops") &&
            enc["kty"] == "RSA" && enc["e"] == "AQAB" && enc["alg"] == "RSA-OAEP-256" &&
            enc["ext"] == true && enc["key_ops"] == listOf("encrypt"))
        require(BigInteger(1, decode(enc["n"], 384..384, true)).bitLength() == 3072)
        require(sig.keys == setOf("kty", "crv", "x", "y", "ext", "key_ops") &&
            sig["kty"] == "EC" && sig["crv"] == "P-256" && sig["ext"] == true &&
            sig["key_ops"] == listOf("verify"))
        val x = BigInteger(1, decode(sig["x"], 32..32, true))
        val y = BigInteger(1, decode(sig["y"], 32..32, true))
        val spec = java.security.AlgorithmParameters.getInstance("EC").apply {
            init(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val p = (spec.curve.field as java.security.spec.ECFieldFp).p
        require(x < p && y < p && y.pow(2).mod(p) == (x.pow(3) + spec.curve.a * x + spec.curve.b).mod(p))
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    class Collector {
        private val chunks = mutableMapOf<Int, String>()
        private var digest = ""
        private var count = 0
        private var start = 0L
        val progress: String get() = "${chunks.size} of $count frames"

        fun add(frame: String, now: Long): Package? {
            require(frame.length in 1..470)
            val match = FRAME.matchEntire(frame) ?: error("Invalid V Cipher QR frame")
            val (hash, totalText, indexText, chunk) = match.destructured
            val total = totalText.toInt()
            val index = indexText.toInt()
            require(total in 1..96 && index in 0 until total && (index == total - 1 || chunk.length == CHUNK))
            if (chunks.isNotEmpty()) {
                require(now >= start && now - start <= 300_000 && hash == digest && count == total)
                require(chunks[index]?.let { it == chunk } != false)
            } else { start = now; digest = hash; count = total }
            chunks[index] = chunk
            if (chunks.size < count) return null
            val bytes = decode((0 until count).joinToString("") { chunks.getValue(it) }, 1..LIMIT)
            require(sha256(bytes) == digest)
            return inspect(bytes.decodeToString(throwOnInvalidSequence = true))
        }
        private companion object {
            val FRAME = Regex("""VCQR1\|([a-f0-9]{64})\|([1-9][0-9]?)\|(0|[1-9][0-9]?)\|([A-Za-z0-9+/=]{1,360})""")
        }
    }
}
