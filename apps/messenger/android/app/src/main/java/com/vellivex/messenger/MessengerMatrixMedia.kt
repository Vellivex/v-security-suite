package com.vellivex.messenger

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.MediaSource
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.Session

private const val MAX_CAPTION_BYTES = 1024
private val MIME = Regex("[a-z0-9][a-z0-9.+_-]{0,63}/[a-z0-9][a-z0-9.+_-]{0,63}")
private val MEDIA_ID = Regex("[A-Za-z0-9_-][A-Za-z0-9._~-]{0,254}")
private val random = SecureRandom()

private fun safeName(raw: String): String = raw.substringAfterLast('/').substringAfterLast('\\')
    .filterNot { Character.getType(it) == Character.FORMAT.toInt() || it.isISOControl() || it in '\u2028'..'\u2029' }
    .trim().take(120).takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "Attachment"

private fun kindFor(mime: String, voice: Boolean) = when {
    mime == "image/gif" -> MessengerAttachmentKind.Gif
    mime in setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "image/avif") -> MessengerAttachmentKind.Image
    mime in setOf("video/mp4", "video/webm", "video/3gpp", "video/quicktime") -> MessengerAttachmentKind.Video
    mime.startsWith("audio/") -> if (voice) MessengerAttachmentKind.Voice else MessengerAttachmentKind.Audio
    else -> MessengerAttachmentKind.File
}

internal fun attachmentMetadata(
    name: String, mimeType: String, size: Long, voice: Boolean, duration: Long?,
): MessengerAttachment {
    require(size in 1..MAX_ATTACHMENT_BYTES.toLong()) { "Attachment exceeds the size limit" }
    val mime = mimeType.substringBefore(';').trim().lowercase().takeIf(MIME::matches) ?: "application/octet-stream"
    val kind = kindFor(mime, voice)
    require(!voice || (kind == MessengerAttachmentKind.Voice && duration != null && duration in 1..86_400_000L))
    return MessengerAttachment(kind, safeName(name), mime, size, duration?.takeIf { it in 1..86_400_000L })
}

internal fun mediaMessageType(kind: MessengerAttachmentKind): String = when (kind) {
    MessengerAttachmentKind.Image, MessengerAttachmentKind.Gif -> "m.image"
    MessengerAttachmentKind.Audio, MessengerAttachmentKind.Voice -> "m.audio"
    MessengerAttachmentKind.Video -> "m.video"
    MessengerAttachmentKind.File -> "m.file"
}

internal fun mediaContent(meta: MessengerAttachment, caption: String, file: JSONObject): JSONObject {
    require(caption.encodeToByteArray().size <= MAX_CAPTION_BYTES)
    val info = JSONObject().put("mimetype", meta.mimeType).put("size", meta.size)
    meta.durationMillis?.let { info.put("duration", it) }
    return JSONObject().put("msgtype", mediaMessageType(meta.kind)).put("body", caption.ifBlank { meta.name })
        .put("filename", meta.name).put("info", info).put("file", file).apply {
            if (meta.kind == MessengerAttachmentKind.Voice) {
                put("org.matrix.msc3245.voice", JSONObject())
                put("org.matrix.msc1767.audio", JSONObject().put("duration", meta.durationMillis).put("waveform", JSONArray()))
            }
        }
}

private fun aesCtr(mode: Int, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray =
    Cipher.getInstance("AES/CTR/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(input)
    }

private val standard64 = Base64.getEncoder().withoutPadding()
private val url64 = Base64.getUrlEncoder().withoutPadding()

/** Matrix encrypted attachment v2. Only the ciphertext is uploaded; the room event carries this envelope. */
internal class MatrixMediaUpload private constructor(val bytes: ByteArray, private val envelope: JSONObject) {
    fun fileAt(url: String): JSONObject = JSONObject(envelope.toString()).put("url", url)

    companion object {
        fun seal(plaintext: ByteArray): MatrixMediaUpload {
            require(plaintext.size in 1..MAX_ATTACHMENT_BYTES)
            val key = ByteArray(32).also(random::nextBytes)
            val nonce = ByteArray(8).also(random::nextBytes).copyOf(16)
            try {
                val ciphertext = aesCtr(Cipher.ENCRYPT_MODE, key, nonce, plaintext)
                val jwk = JSONObject().put("kty", "oct").put("alg", "A256CTR").put("ext", true)
                    .put("key_ops", JSONArray().put("encrypt").put("decrypt"))
                    .put("k", url64.encodeToString(key))
                val digest = MessageDigest.getInstance("SHA-256").digest(ciphertext)
                val envelope = JSONObject().put("v", "v2").put("key", jwk).put("iv", standard64.encodeToString(nonce))
                    .put("hashes", JSONObject().put("sha256", standard64.encodeToString(digest)))
                return MatrixMediaUpload(ciphertext, envelope)
            } finally {
                key.fill(0)
            }
        }
    }
}

/** Deliberately has no data-class toString. The key is part of the authenticated room message. */
internal class MatrixMediaFile private constructor(
    val server: String, val mediaId: String, private val key: String, private val iv: String, private val digest: String,
) {
    fun sameAs(other: MatrixMediaFile): Boolean =
        server == other.server && mediaId == other.mediaId && key == other.key && iv == other.iv && digest == other.digest

    fun decrypt(ciphertext: ByteArray): ByteArray {
        val actual = MessageDigest.getInstance("SHA-256").digest(ciphertext)
        check(MessageDigest.isEqual(actual, Base64.getDecoder().decode(digest)))
        val rawKey = Base64.getUrlDecoder().decode(key)
        return try {
            aesCtr(Cipher.DECRYPT_MODE, rawKey, Base64.getDecoder().decode(iv), ciphertext)
        } finally {
            rawKey.fill(0)
        }
    }

    companion object {
        fun parse(file: JSONObject?, server: String): MatrixMediaFile? {
            if (file?.optString("v") != "v2") return null
            val url = file.optString("url")
            val prefix = "mxc://$server/"
            if (!url.startsWith(prefix)) return null
            val id = url.removePrefix(prefix).takeIf(MEDIA_ID::matches) ?: return null
            val jwk = file.optJSONObject("key") ?: return null
            if (jwk.optString("kty") != "oct" || jwk.optString("alg") != "A256CTR" || !jwk.optBoolean("ext")) return null
            val ops = jwk.optJSONArray("key_ops") ?: return null
            if (ops.length() != 2 || (0 until ops.length()).map { ops.optString(it) }.toSet() != setOf("encrypt", "decrypt")) return null
            val key = jwk.optString("k")
            val iv = file.optString("iv")
            val hash = file.optJSONObject("hashes")?.optString("sha256") ?: return null
            if (key.length != 43 || iv.length != 22 || hash.length != 43) return null
            return try {
                val k = Base64.getUrlDecoder().decode(key)
                val validKey = k.size == 32 && url64.encodeToString(k) == key
                k.fill(0)
                if (!validKey || Base64.getDecoder().decode(iv).size != 16 || Base64.getDecoder().decode(hash).size != 32) null
                else MatrixMediaFile(server, id, key, iv, hash)
            } catch (_: IllegalArgumentException) { null }
        }
    }
}

internal class IncomingMedia(val meta: MessengerAttachment, val caption: String, val file: MatrixMediaFile, val ticket: ViewOnceTicket? = null)

internal fun incomingMedia(type: MessageType, server: String): IncomingMedia? {
    fun from(name: String, caption: String?, source: MediaSource, size: ULong?, mime: String?, duration: Long?, voice: Boolean, expected: String): IncomingMedia? {
        if (size == null || size == 0uL || size > MAX_ATTACHMENT_BYTES.toULong() || mime == null) return null
        val metadata = attachmentMetadata(name, mime, size.toLong(), voice, duration)
        // A mismatched content type can still be manually saved as an opaque file.
        val meta = if (mediaMessageType(metadata.kind) == expected) metadata else metadata.copy(kind = MessengerAttachmentKind.File)
        val file = MatrixMediaFile.parse(JSONObject(source.toJson()).optJSONObject("file"), server) ?: return null
        return IncomingMedia(meta, caption.orEmpty().take(MAX_CAPTION_BYTES), file)
    }
    return try {
        when (type) {
            is MessageType.Image -> type.content.run { from(filename, caption, source, info?.size, info?.mimetype, null, false, "m.image") }
            is MessageType.Video -> type.content.run { from(filename, caption, source, info?.size, info?.mimetype, info?.duration?.toMillis(), false, "m.video") }
            is MessageType.Audio -> type.content.run { from(filename, caption, source, info?.size, info?.mimetype, info?.duration?.toMillis(), voice != null, "m.audio") }
            is MessageType.File -> type.content.run { from(filename, caption, source, info?.size, info?.mimetype, null, false, "m.file") }
            else -> null
        }
    } catch (_: Exception) { null }
}

/** Authenticated Matrix v1 media download. Only the current homeserver receives the token. */
internal suspend fun downloadMedia(session: Session, origin: String, file: MatrixMediaFile, size: Long,
    expiresAt: Long? = null): ByteArray {
    suspend fun checkRead() {
        currentCoroutineContext().ensureActive()
        check(mediaDeadlineOpen(expiresAt, System.currentTimeMillis()))
    }
    require(size in 1..MAX_ATTACHMENT_BYTES.toLong())
    checkRead()
    val server = android.net.Uri.encode(file.server)
    val url = URL("$origin/_matrix/client/v1/media/download/$server/${file.mediaId}?allow_redirect=false")
    val http = url.openConnection() as HttpURLConnection
    val result = ByteArray(size.toInt())
    try {
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
        http.connectTimeout = 10_000
        http.readTimeout = 10_000
        http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
        http.setRequestProperty("Accept-Encoding", "identity")
        check(http.responseCode == 200)
        if (http.contentLengthLong >= 0) check(http.contentLengthLong == size)
        val deadline = android.os.SystemClock.elapsedRealtime() + 40_000
        http.inputStream.use { input ->
            var offset = 0
            while (offset < result.size) {
                checkRead()
                check(android.os.SystemClock.elapsedRealtime() < deadline)
                val count = input.read(result, offset, minOf(32 * 1024, result.size - offset))
                check(count > 0)
                offset += count
            }
            checkRead()
            check(input.read() == -1)
        }
        checkRead()
        return file.decrypt(result)
    } finally {
        result.fill(0)
        http.disconnect()
    }
}
