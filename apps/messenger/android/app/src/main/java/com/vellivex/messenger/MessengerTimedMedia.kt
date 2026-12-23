package com.vellivex.messenger

import org.json.JSONObject

// A v1 timed-text reader ignores this version. Other clients see only a
// generic text fallback, never an ordinary Matrix attachment at the top level.
private const val TIMED_MEDIA_VERSION = 2
private const val TIMED_DOCUMENT_VERSION = 3
private const val TIMED_PDF_VERSION = 4

private fun MessengerAttachment.timerVersion() = when {
    isPrivatePdf() -> TIMED_PDF_VERSION
    kind == MessengerAttachmentKind.File -> TIMED_DOCUMENT_VERSION
    else -> TIMED_MEDIA_VERSION
}

// Each selection starts with the shorter conversation default. The sender
// can change the personal choice, subject to the destination's shared cap.
internal fun initialMediaTimer(personal: ChatTimerChoice?, room: MessengerRoom?): ChatTimerChoice? {
    if (room == null || personal == null || room.sharedTimerUnavailable) return null
    val shared = if (room.sharedTextMillis == 0L) null else ChatExpiry.fromMillis(room.sharedTextMillis) ?: return null
    return ChatTimerChoice(earlierTextTimer(personal.duration, shared))
}

internal fun MessengerAttachment.supportsMediaTimer(): Boolean =
    !viewOnce && (kind != MessengerAttachmentKind.File || isPrivateTextDocument() || isPrivatePdf())

// Use a new object for each encrypted copy. Never take an earlier check
// from a different room, extend the reviewed choice or let a disabled rule
// undo a limit that was checked before uploading. A null result blocks the
// send. A non-null result with no duration means no timer is required.
internal class SharedMediaLimit private constructor(
    private val roomId: String,
    private val meta: MessengerAttachment,
    private val once: Boolean,
    val duration: ChatExpiry?,
) {
    fun recheck(destination: String, shared: ChatExpiry?): SharedMediaLimit? {
        if (roomId != destination) return null
        // A document reviewed without a timer has not been through the
        // private reader. Never turn it into a timed file without validation.
        if (duration == null && shared != null && meta.kind == MessengerAttachmentKind.File) return null
        return beforeUpload(destination, meta, once, duration, shared)
    }

    companion object {
        fun beforeUpload(destination: String, meta: MessengerAttachment, once: Boolean,
            reviewed: ChatExpiry?, shared: ChatExpiry?): SharedMediaLimit? {
            val limit = earlierTextTimer(reviewed, shared)
            if (destination.isBlank() || meta.viewOnce || (once && !meta.allowsViewOnce()) ||
                (limit != null && (once || !meta.supportsMediaTimer()))) return null
            return SharedMediaLimit(destination, meta, once, limit)
        }
    }
}

// A local incoming timer can cover a file type that a sender cannot send as
// timed media. Do not download it or fall back to an external document viewer.
internal fun MessengerMessage.canPreviewTimedFile(): Boolean =
    expiresAt == null || attachment?.kind != MessengerAttachmentKind.File || attachment.supportsMediaTimer()

internal fun MessengerMessage.canExportAttachment(): Boolean =
    attachment?.viewOnce == false && expiresAt == null

internal fun MessengerMessage.liveAttachment(at: Long = System.currentTimeMillis()): Boolean =
    attachment != null && mediaDeadlineOpen(expiresAt, at)

internal class TimedMedia(val media: IncomingMedia, val expiresAt: Long, val forwarded: Boolean)

internal fun timedMediaContent(meta: MessengerAttachment, caption: String, file: JSONObject, expiry: ChatExpiry,
    server: String, forwarded: Boolean = false): JSONObject {
    require(meta.supportsMediaTimer())
    val nested = mediaContent(meta, caption, file)
    require(parseOrdinaryMedia(nested, server)?.meta == meta)
    val version = meta.timerVersion()
    val timed = JSONObject().put("version", version)
        .put("duration_ms", expiry.millis).put("media", nested)
    // Preserve the provenance inside the strict timed envelope. An older
    // reader rejects the extra member instead of displaying a permanent file.
    if (forwarded) timed.put(FORWARDED_FIELD, true)
    return JSONObject().put("msgtype", "m.text").put("body", TIMED_FALLBACK).put(EXPIRY_FIELD, timed)
}

// Called on the authenticated original event. Unrecognised metadata, mixed
// controls and malformed timers must never fall back to permanent media.
internal fun parseTimedMedia(content: JSONObject, sentAt: Long, server: String, now: Long): TimedMedia? {
    if (sentAt <= 0L || now < 0L || content.opt("msgtype") != "m.text" || content.opt("body") != TIMED_FALLBACK ||
        content.keys().asSequence().any { it !in setOf("msgtype", "body", EXPIRY_FIELD, "m.mentions") }) return null
    val timed = content.optJSONObject(EXPIRY_FIELD) ?: return null
    val forwarded = timed.opt(FORWARDED_FIELD) == true
    if (timed.length() != (if (forwarded) 4 else 3)) return null
    val millis = timed.opt("duration_ms")
    if (millis !is Int && millis !is Long) return null
    val lifetime = ChatExpiry.fromMillis((millis as Number).toLong()) ?: return null
    if (sentAt > Long.MAX_VALUE - lifetime.millis) return null
    val deadline = sentAt + lifetime.millis
    if (now >= deadline) return null
    val nested = timed.optJSONObject("media") ?: return null
    val media = parseOrdinaryMedia(nested, server) ?: return null
    if (!media.meta.supportsMediaTimer()) return null
    val version = media.meta.timerVersion()
    if (timed.opt("version") != version) return null
    return TimedMedia(media, deadline, forwarded)
}
