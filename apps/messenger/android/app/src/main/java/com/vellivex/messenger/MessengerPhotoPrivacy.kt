// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.Locale

private val photoExtensions = setOf("jpg", "jpeg", "jpe", "jfif", "png", "gif", "webp", "avif", "heif",
    "heic", "hif", "bmp", "tif", "tiff", "dng")
private val photoBrands = setOf("avif", "avis", "heic", "heix", "hevc", "hevx", "mif1", "msf1", "heis", "hevm")

private fun ByteArray.marker(offset: Int, text: String): Boolean =
    size >= offset + text.length && text.indices.all { this[offset + it].toInt() and 255 == text[it].code }

/** The generic file picker and Android Sharesheet can supply a misleading name and media type. */
internal fun isPhotoPayload(name: String, mime: String, bytes: ByteArray): Boolean =
    mime.startsWith("image/", ignoreCase = true) ||
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in photoExtensions ||
        bytes.marker(0, "\u00ff\u00d8\u00ff") || bytes.marker(0, "\u0089PNG\r\n\u001a\n") ||
        bytes.marker(0, "GIF87a") || bytes.marker(0, "GIF89a") ||
        (bytes.marker(0, "RIFF") && bytes.marker(8, "WEBP")) ||
        bytes.marker(0, "II*\u0000") || bytes.marker(0, "MM\u0000*") ||
        (bytes.marker(4, "ftyp") && photoBrands.any { bytes.marker(8, it) })

/**
 * Standalone photo imports and forwards use only decoded, upright pixels. A fresh sRGB
 * surface avoids carrying the source profile, gain map, thumbnail, EXIF, XMP or trailing bytes.
 * Non-image files are unchanged. An unreadable image is never sent as an original on failure.
 */
internal fun privatePhotoDraft(name: String, mime: String, bytes: ByteArray): MessengerMediaDraft? {
    if (!isPhotoPayload(name, mime, bytes)) return null
    try {
        require(bytes.size in 1..MAX_ATTACHMENT_BYTES)
        if (bytes.marker(0, "GIF87a") || bytes.marker(0, "GIF89a")) {
            return MessengerMediaDraft(photoFileName(name, "gif"), "image/gif", cleanGif(bytes))
        }
        val source = editorBitmap(bytes)
        try {
            val png = bytes.marker(0, "\u0089PNG\r\n\u001a\n") || source.hasAlpha()
            val pixels = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(pixels)
                if (!png) canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(source, 0f, 0f, null)
                val kind = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val output = ByteArrayOutputStream()
                check(pixels.compress(kind, if (png) 100 else 92, output))
                require(output.size() in 1..MAX_ATTACHMENT_BYTES)
                val filename = photoFileName(name, if (png) "png" else "jpg")
                return MessengerMediaDraft(filename, if (png) "image/png" else "image/jpeg", output.toByteArray())
            } finally { pixels.recycle() }
        } finally { source.recycle() }
    } catch (_: Exception) {
        throw MessengerFailure("Couldn’t remove image metadata. Choose a smaller supported photo or GIF.")
    }
}

private fun photoFileName(name: String, extension: String): String =
    safeMediaName(name).substringBeforeLast('.').take(112).ifBlank { "Photo" } + "." + extension

/** Preserve GIF image blocks, delays, transparency and loop count. Drop comments, plain text,
 * XMP, other application extensions and all data beyond the terminator. Bound every offset. */
internal fun cleanGif(bytes: ByteArray): ByteArray {
    require(bytes.size in 14..MAX_ATTACHMENT_BYTES && (bytes.marker(0, "GIF87a") || bytes.marker(0, "GIF89a")))
    fun u8(pos: Int): Int {
        require(pos in bytes.indices)
        return bytes[pos].toInt() and 255
    }
    fun u16(pos: Int) = u8(pos) or (u8(pos + 1) shl 8)
    fun palette(packed: Int) = if (packed and 128 == 0) 0 else 3 * (2 shl (packed and 7))
    val width = u16(6)
    val height = u16(8)
    require(width in 1..16384 && height in 1..16384 && width.toLong() * height <= 64_000_000L)
    var pos = 13 + palette(u8(10))
    require(pos < bytes.size)
    val output = ByteArrayOutputStream(bytes.size)
    output.write(bytes, 0, pos)
    var frames = 0
    fun skipBlocks() {
        do {
            val length = u8(pos++)
            pos += length
            require(pos <= bytes.size)
        } while (length > 0)
    }
    while (pos < bytes.size) {
        val start = pos
        when (u8(pos++)) {
            0x3b -> {
                require(frames > 0)
                output.write(0x3b)
                return output.toByteArray()
            }
            0x21 -> {
                val label = u8(pos++)
                val data = pos
                skipBlocks()
                val keep = when (label) {
                    0xf9 -> u8(data) == 4 && pos - data == 6
                    0xff -> pos - data == 17 && u8(data) == 11 &&
                        (bytes.marker(data + 1, "NETSCAPE2.0") || bytes.marker(data + 1, "ANIMEXTS1.0")) &&
                        u8(data + 12) == 3 && u8(data + 13) == 1
                    else -> false
                }
                if (!keep) continue
            }
            0x2c -> {
                require(u16(pos + 4) in 1..width && u16(pos + 6) in 1..height)
                pos += 9 + palette(u8(pos + 8))
                require(u8(pos++) in 2..8 && u8(pos) > 0)
                skipBlocks()
                frames++
            }
            else -> throw IllegalArgumentException("Invalid GIF block")
        }
        output.write(bytes, start, pos - start)
    }
    throw IllegalArgumentException("Missing GIF terminator")
}
