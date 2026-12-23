// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.Base64
import org.json.JSONObject

/** Only for the authenticated inner message. Keep the key out of logs and UI models. */
internal class ProtectedMedia(
    val media: IncomingMedia,
    val expiresAt: Long? = null,
    val forwarded: Boolean = false,
    val profile: Boolean = false,
)

private val mediaTypes = setOf("m.image", "m.video", "m.audio", "m.file")
private val mediaFields = setOf("file", "url", "filename", "info", "thumbnail_file", "thumbnail_url",
    "org.matrix.msc3245.voice", "org.matrix.msc1767.audio", VIEW_ONCE_FIELD)

// Route malformed media here too. A failed parse must never reveal a fallback
// caption, start a preview or be retried as a regular Matrix attachment.
internal fun isProtectedMediaContent(content: JSONObject): Boolean {
    val expiry = content.optJSONObject(EXPIRY_FIELD)
    return content.opt("msgtype") in mediaTypes || mediaFields.any(content::has) ||
        expiry?.has("media") == true || expiry?.opt("version") in setOf(2, 3, 4)
}

internal fun parseProtectedMedia(content: JSONObject, sentAt: Long, server: String, now: Long): ProtectedMedia? {
    if (sentAt <= 0L || now < 0L || server.isBlank() || content.has("m.mentions")) return null
    if (content.has(VIEW_ONCE_FIELD)) {
        if (content.length() != 3 || content.opt("msgtype") != "m.text" ||
            content.opt("body") != VIEW_ONCE_FALLBACK) return null
        val payload = content.optJSONObject(VIEW_ONCE_FIELD) ?: return null
        val duration = payload.opt("duration")
        if (payload.length() != (if (payload.has("duration")) 7 else 6) ||
            payload.opt("epoch") !is String || payload.opt("seed") !is String ||
            payload.opt("size").let { it !is Int && it !is Long } ||
            (payload.has("duration") && duration !is Int && duration !is Long) ||
            !strictProtectedMediaFile(payload.optJSONObject("file"))) return null
        val media = parseViewOnce(content, server) ?: return null
        if (media.meta.mimeType != payload.opt("mimetype") ||
            media.meta.durationMillis != (duration as? Number)?.toLong()) return null
        return ProtectedMedia(media)
    }
    if (content.has(EXPIRY_FIELD)) {
        val nested = content.optJSONObject(EXPIRY_FIELD)?.optJSONObject("media") ?: return null
        if (nested.has("m.mentions") || !strictProtectedMediaFile(nested.optJSONObject("file"))) return null
        val timed = parseTimedMedia(content, sentAt, server, now) ?: return null
        return ProtectedMedia(timed.media, timed.expiresAt, timed.forwarded)
    }

    val profile = content.has(PROFILE_SHARE_FIELD)
    val forwarded = content.has(FORWARDED_FIELD)
    if ((profile && (forwarded || content.opt(PROFILE_SHARE_FIELD) != true)) ||
        (forwarded && content.opt(FORWARDED_FIELD) != true) || !strictProtectedMediaFile(content.optJSONObject("file"))) return null
    // Do not mutate the authenticated message. Receipt and profile checks may still need its controls.
    val ordinary = if (!profile && !forwarded) content else JSONObject().apply {
        content.keys().asSequence().filter { it != PROFILE_SHARE_FIELD && it != FORWARDED_FIELD }
            .forEach { put(it, content.get(it)) }
    }
    val media = parseOrdinaryMedia(ordinary, server) ?: return null
    if (profile && (media.meta.mimeType != "image/jpeg" || media.meta.name != "profile.jpg" ||
        media.meta.durationMillis != null)) return null
    return ProtectedMedia(media, forwarded = forwarded, profile = profile)
}

// MatrixMediaFile.parse checks the v2 cipher, key, operations, URL and lengths.
// The protected format only accepts the exact output of MatrixMediaUpload.seal,
// without SDK extensions, JSON type coercion or noncanonical base64 spellings.
internal fun strictProtectedMediaFile(file: JSONObject?): Boolean {
    if (file == null || file.length() != 5 || file.opt("url") !is String) return false
    val jwk = file.optJSONObject("key") ?: return false
    val hashes = file.optJSONObject("hashes") ?: return false
    return jwk.length() == 5 && jwk.opt("ext") == true && jwk.opt("k") is String &&
        hashes.length() == 1 && canonicalMediaValue(hashes.opt("sha256"), 32) &&
        canonicalMediaValue(file.opt("iv"), 16)
}

private fun canonicalMediaValue(value: Any?, size: Int): Boolean {
    if (value !is String || value.length != (size * 8 + 5) / 6) return false
    return try {
        val decoded = Base64.getDecoder().decode(value)
        decoded.size == size && Base64.getEncoder().withoutPadding().encodeToString(decoded) == value
    } catch (_: IllegalArgumentException) { false }
}
