package com.vellivex.messenger

import java.io.ByteArrayOutputStream

// Encode just the app's fixed-size, locally painted stickers. No external image parser,
// network catalogue or query disclosure is needed. Eight-bit palette, transparent index 0.
internal fun stickerGif(edge: Int, frames: Int, paint: (Int, IntArray) -> Unit): ByteArray {
    require(edge in 1..256 && frames in 2..12)
    val out = ByteArrayOutputStream()
    fun bytes(vararg values: Int) { for (n in values) out.write(n) }
    fun word(n: Int) = bytes(n, n ushr 8)
    out.write("GIF89a".encodeToByteArray())
    word(edge); word(edge); bytes(0xf7, 0, 0)
    for (i in 0..255) bytes((i ushr 5) * 255 / 7, (i ushr 2 and 7) * 255 / 7, (i and 3) * 85)
    bytes(0x21, 0xff, 11)
    out.write("NETSCAPE2.0".encodeToByteArray())
    bytes(3, 1, 0, 0, 0)
    val pixels = IntArray(edge * edge)
    repeat(frames) { step ->
        paint(step, pixels)
        bytes(0x21, 0xf9, 4, 9, 10, 0, 0, 0, 0x2c)
        word(0); word(0); word(edge); word(edge); bytes(0, 8)
        val data = ByteArrayOutputStream()
        var pending = 0
        var bits = 0
        fun emit(code: Int) {
            pending = pending or (code shl bits)
            bits += 9
            while (bits >= 8) {
                data.write(pending)
                pending = pending ushr 8
                bits -= 8
            }
        }
        // Reset before the next code-width transition so every symbol fits nine bits.
        val dictionary = HashMap<Int, Int>(340)
        emit(256)
        var prefix = -1
        for (pixel in pixels) {
            val index = if (pixel ushr 24 < 128) 0 else
                ((pixel ushr 16 and 224) or (pixel ushr 11 and 28) or (pixel ushr 6 and 3)).coerceAtLeast(1)
            if (prefix < 0) { prefix = index; continue }
            val pair = (prefix shl 8) or index
            val known = dictionary[pair]
            if (known != null) prefix = known else {
                emit(prefix)
                if (dictionary.size >= 251) { emit(256); dictionary.clear() }
                else dictionary[pair] = dictionary.size + 258
                prefix = index
            }
        }
        emit(prefix); emit(257)
        if (bits > 0) data.write(pending)
        val encoded = data.toByteArray()
        for (offset in encoded.indices step 255) {
            val count = minOf(255, encoded.size - offset)
            out.write(count); out.write(encoded, offset, count)
        }
        out.write(0)
    }
    out.write(0x3b)
    return out.toByteArray()
}
