package com.vellivex.messenger

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.matrix.rustcomponents.sdk.Session
import java.util.Base64
import org.json.JSONObject

internal const val VIEW_ONCE_FIELD = "com.vellivex.view_once"
internal const val VIEW_ONCE_FALLBACK = "View-once media · open in an updated Vellivex Messenger"

internal fun MessengerAttachment.allowsViewOnce() = kind == MessengerAttachmentKind.Image || kind == MessengerAttachmentKind.Video

private val ticketPattern = Regex("[A-Za-z0-9_-]{43}")
private val ticketEncoding = Base64.getUrlEncoder().withoutPadding()

// Only the recipient-specific token leaves the encrypted room. Recipients of the
// same group message send unrelated tokens and the server never receives the seed.
internal class ViewOnceTicket(private val epoch: String, private val seed: ByteArray) {
    fun claimFor(account: String): JSONObject {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(seed, "HmacSHA256"))
        val token = ticketEncoding.encodeToString(mac.doFinal(("vellivex-view-once-v2\u0000" + account).encodeToByteArray()))
        return JSONObject().put("action", "claim").put("epoch", epoch).put("token", token)
    }
}

/** A recovered account, a closed room, or a cancelled reader must not spend an unopened grant. */
internal suspend fun claimForCurrentView(stillCurrent: suspend () -> Boolean, claim: () -> Boolean): Boolean {
    currentCoroutineContext().ensureActive()
    if (!stillCurrent()) return false
    currentCoroutineContext().ensureActive()
    return claim()
}

internal fun viewOnceRequest(session: Session, origin: String, body: JSONObject): JSONObject {
    val http = URL("$origin/_synapse/client/vellivex/media/view-once").openConnection() as HttpURLConnection
    try {
        http.requestMethod = "POST"
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
        http.connectTimeout = 10_000
        http.readTimeout = 10_000
        http.doOutput = true
        http.setRequestProperty("Content-Type", "application/json")
        http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
        val payload = body.toString().encodeToByteArray()
        http.setFixedLengthStreamingMode(payload.size)
        http.outputStream.use { it.write(payload) }
        check(http.responseCode == 200)
        val bytes = ByteArray(256)
        val size = http.inputStream.use { input ->
            var used = 0
            while (used < bytes.size) {
                val count = input.read(bytes, used, bytes.size - used)
                if (count < 0) break
                check(count > 0)
                used += count
            }
            check(used in 1 until bytes.size)
            used
        }
        return JSONObject(String(bytes, 0, size, Charsets.UTF_8))
    } finally { http.disconnect() }
}

// Older clients see a text placeholder, with no ordinary media source to preview or export.
internal fun viewOnceContent(meta: MessengerAttachment, file: JSONObject, epoch: String): JSONObject {
    require(meta.allowsViewOnce() && ticketPattern.matches(epoch))
    val seed = ByteArray(32).also(SecureRandom()::nextBytes)
    val payload = JSONObject().put("version", 2).put("epoch", epoch).put("seed", ticketEncoding.encodeToString(seed))
        .put("mimetype", meta.mimeType).put("size", meta.size).put("file", file)
    meta.durationMillis?.let { payload.put("duration", it) }
    return JSONObject().put("msgtype", "m.text").put("body", VIEW_ONCE_FALLBACK).put(VIEW_ONCE_FIELD, payload)
}

internal fun parseViewOnce(content: JSONObject, server: String): IncomingMedia? {
    if (content.optString("msgtype") != "m.text" || content.optString("body") != VIEW_ONCE_FALLBACK) return null
    val payload = content.optJSONObject(VIEW_ONCE_FIELD) ?: return null
    if (payload.opt("version") != 2) return null
    val epoch = payload.optString("epoch").takeIf(ticketPattern::matches) ?: return null
    val encodedSeed = payload.optString("seed").takeIf(ticketPattern::matches) ?: return null
    val seed = Base64.getUrlDecoder().decode(encodedSeed)
    if (seed.size != 32 || ticketEncoding.encodeToString(seed) != encodedSeed) return null
    val size = payload.optLong("size", -1)
    if (size !in 1..MAX_ATTACHMENT_BYTES.toLong()) return null
    val file = MatrixMediaFile.parse(payload.optJSONObject("file"), server) ?: return null
    val meta = attachmentMetadata("View-once media", payload.optString("mimetype"), size, false,
        payload.optLong("duration", -1).takeIf { it > 0 })
    if (!meta.allowsViewOnce()) return null
    val name = if (meta.kind == MessengerAttachmentKind.Video) "View-once video" else "View-once photo"
    return IncomingMedia(meta.copy(name = name, viewOnce = true), "", file, ViewOnceTicket(epoch, seed))
}

// Empty, hashed markers live beside the private Matrix store and are removed by its normal erasure path.
internal class ViewOnceReceipts(private val sessionDirectory: File) {
    private fun marker(room: String, event: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest((room + "\u0000" + event).encodeToByteArray())
        return File(sessionDirectory, "opened-" + Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
    }

    fun contains(room: String, event: String) = marker(room, event).exists()

    fun consume(room: String, event: String): Boolean {
        if (!marker(room, event).createNewFile()) return false
        // Commit the directory entry before allowing any plaintext to leave the repository.
        FileChannel.open(sessionDirectory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        return true
    }
}
