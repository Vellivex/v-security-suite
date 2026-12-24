// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

// Pad the authenticated plaintext before encryption. JSON accepts trailing
// ASCII space, including on older peers. No padding count or new field is on
// the wire. This blurs message lengths, not timing or network identities.
internal fun paddedMessageBytes(json: String): ByteArray {
    val bytes = json.encodeToByteArray(throwOnInvalidSequence = true)
    // Respect the existing Matrix, automatic-packet and notes size limits.
    if (bytes.size >= 25_600) return bytes
    val step = when {
        bytes.size <= 1024 -> 1024
        bytes.size <= 4096 -> 512
        else -> 1024
    }
    val size = ((bytes.size + step - 1) / step).coerceAtLeast(1) * step
    if (size == bytes.size) return bytes
    return try { bytes.copyOf(size).apply { fill(0x20,bytes.size,size) } }
    finally { bytes.fill(0) }
}
