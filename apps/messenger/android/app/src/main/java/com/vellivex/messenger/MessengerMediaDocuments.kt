package com.vellivex.messenger

import java.nio.ByteBuffer
import java.nio.CharBuffer

// Only files we can display completely inside the locked application can disappear.
// In particular, do not trust an extension or hand the plaintext to another app.
private val PRIVATE_TEXT_TYPES = setOf("text/plain", "text/markdown", "text/x-markdown", "text/csv", "text/tab-separated-values",
    "application/json", "text/json", "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml",
    "text/calendar", "text/vcard", "text/x-vcard", "text/vtt", "application/x-subrip", "text/x-log")

// PDFs can only be viewed in a short-lived, isolated rasteriser on Android 11+.
// Never infer this privilege from a filename or accept a document as executable content.
internal fun MessengerAttachment.isPrivatePdf() =
    kind == MessengerAttachmentKind.File && !viewOnce && durationMillis == null &&
        mimeType == "application/pdf" && size in 64L..4_194_304L

internal fun ByteArray.hasPdfHeader(): Boolean = size >= 8 &&
    this[0] == 37.toByte() && this[1] == 80.toByte() && this[2] == 68.toByte() &&
    this[3] == 70.toByte() && this[4] == 45.toByte() && this[5].toInt() in 49..50 &&
    this[6] == 46.toByte() && this[7].toInt() in 48..57
private const val PAGE_BYTES = 4096
private const val PAGE_LINES = 256
private const val MAX_PAGES = 4096

internal fun MessengerAttachment.isPrivateTextDocument() =
    kind == MessengerAttachmentKind.File && !viewOnce && durationMillis == null &&
        mimeType in PRIVATE_TEXT_TYPES && size in 1..MAX_ATTACHMENT_BYTES.toLong()

/** Store page offsets only. The chat controls the lifetime of the original byte array. */
internal class PrivateTextDocument private constructor(private val offsets: IntArray) {
    val pages get() = offsets.lastIndex

    fun page(bytes: ByteArray, index: Int): String {
        require(bytes.size == offsets.last() && index in 0 until pages)
        val start = offsets[index]
        return String(bytes, start, offsets[index + 1] - start, Charsets.UTF_8).filterNot {
            it == '\u0000' || Character.getType(it) == Character.FORMAT.toInt()
        }
    }

    companion object {
        private fun endOffset(bytes: ByteArray, start: Int): Int {
            var end = minOf(start + PAGE_BYTES, bytes.size)
            // A page may not split a UTF-8 sequence or a Windows line ending.
            if (end < bytes.size) {
                while (end > start && (bytes[end].toInt() and 0xc0) == 0x80) end--
                if (end > start && bytes[end - 1] == 13.toByte() && bytes[end] == 10.toByte()) end--
            }
            var breaks = 0
            for (i in start until end) {
                // In UTF-8 U+2028 and U+2029 end with 0xA8 and 0xA9, respectively.
                val lineBreak = when (bytes[i]) {
                    10.toByte() -> true
                    13.toByte() -> i + 1 == end || bytes[i + 1] != 10.toByte()
                    0xa8.toByte(), 0xa9.toByte() -> i >= start + 2 &&
                        bytes[i - 2] == 0xe2.toByte() && bytes[i - 1] == 0x80.toByte()
                    else -> false
                }
                if (lineBreak && ++breaks == PAGE_LINES) return i + 1
            }
            return end
        }

        // Run on a worker. Decode every byte strictly, including the tail beyond page one.
        // Bound both page size and line count for the Android text layout engine.
        fun inspect(meta: MessengerAttachment, bytes: ByteArray): PrivateTextDocument? {
            if (!meta.isPrivateTextDocument() || meta.size != bytes.size.toLong()) return null
            val offsets = mutableListOf(0)
            val decoder = Charsets.UTF_8.newDecoder()
            val scratch = CharBuffer.allocate(PAGE_BYTES)
            var visible = false
            try {
                while (offsets.last() < bytes.size) {
                    if (offsets.size > MAX_PAGES) return null
                    val start = offsets.last()
                    val end = endOffset(bytes, start)
                    if (end == start) return null
                    scratch.clear()
                    val input = ByteBuffer.wrap(bytes, start, end - start)
                    decoder.reset()
                    if (!decoder.decode(input, scratch, true).isUnderflow || input.hasRemaining() ||
                        !decoder.flush(scratch).isUnderflow) return null
                    scratch.flip()
                    for (i in 0 until scratch.length) {
                        val c = scratch[i]
                        if (c.isISOControl() && c !in "\r\n\t") return null
                        if (!c.isWhitespace() && Character.getType(c) != Character.FORMAT.toInt()) visible = true
                    }
                    offsets.add(end)
                }
                return if (visible) PrivateTextDocument(offsets.toIntArray()) else null
            } finally {
                scratch.array().fill('\u0000')
            }
        }
    }
}

// The send and receive paths must agree on which private reader validates a timed
// document. A PDF must pass the isolated rasteriser. A header alone is insufficient.
internal suspend fun validateTimedDocument(meta: MessengerAttachment, bytes: ByteArray,
    expiresAt: Long? = null, now: () -> Long = System::currentTimeMillis,
    renderFirstPage: suspend () -> Boolean): Boolean {
    if (meta.size != bytes.size.toLong() || !mediaDeadlineOpen(expiresAt, now())) return false
    val valid = when {
        meta.isPrivatePdf() -> bytes.hasPdfHeader() && renderFirstPage()
        meta.isPrivateTextDocument() -> PrivateTextDocument.inspect(meta, bytes) != null
        else -> false
    }
    return valid && mediaDeadlineOpen(expiresAt, now())
}
