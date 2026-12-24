// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessengerPrivacyTest {
    private val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")
    private val header = gif.copyOfRange(0, 19)
    private val image = gif.copyOfRange(19, gif.size - 1)
    private val end = byteArrayOf(0x3b)

    @Test fun onlyTheCurrentCopyQualifiesAtItsOwnDeadline() {
        val old = PrivateClipTicket("one", PRIVATE_CLIP_LIFETIME)
        val latest = PrivateClipTicket("two", 500L + PRIVATE_CLIP_LIFETIME)
        assertFalse(old.matches("one", 29_999L))
        assertTrue(old.matches("one", 30_000L))
        assertFalse(old.matches(null, 30_001L))
        assertFalse(old.matches("two", 30_001L))
        assertFalse(latest.matches("two", 30_001L))
        assertTrue(latest.matches("two", 30_500L))
        assertFalse(latest.matches("one", Long.MAX_VALUE))
    }

    @Test fun filePickerDoesNotRelyOnTheDeclaredImageType() {
        for (signature in listOf(gif, byteArrayOf(-1, -40, -1), "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1),
            "RIFF0000WEBP".encodeToByteArray(), "0000ftypavif".encodeToByteArray(), "0000ftypheic".encodeToByteArray())) {
            assertTrue(isPhotoPayload("file", "application/octet-stream", signature))
        }
        assertTrue(isPhotoPayload("FILE.JPG", "application/octet-stream", byteArrayOf()))
        assertTrue(isPhotoPayload("file", "image/webp", byteArrayOf()))
        assertFalse(isPhotoPayload("report.pdf", "application/pdf", "%PDF-1.4".encodeToByteArray()))
        assertFalse(isPhotoPayload("clip.mp4", "video/mp4", "0000ftypisom".encodeToByteArray()))
    }

    @Test fun gifKeepsFramesAndLoopButNoMetadataOrTrailerPayload() {
        val loop = byteArrayOf(33, -1, 11) + "NETSCAPE2.0".encodeToByteArray() + byteArrayOf(3, 1, 0, 0, 0)
        val timing = byteArrayOf(33, -7, 4, 1, 10, 0, 0, 0)
        val comment = byteArrayOf(33, -2, 3, 71, 80, 83, 0)
        val xmp = byteArrayOf(33, -1, 11) + "XMP DataXMP".encodeToByteArray() + byteArrayOf(3, 71, 80, 83, 0)
        val clean = header + loop + timing + image + timing + image + end
        val dirty = header + loop + comment + timing + image + xmp + timing + image + end + comment
        assertArrayEquals(clean, cleanGif(dirty))
        assertArrayEquals(gif, cleanGif(gif))
        val prepared = requireNotNull(privatePhotoDraft("file.bin", "application/octet-stream", dirty))
        assertArrayEquals(clean, prepared.bytes)
        assertEquals("image/gif", prepared.mime)
        assertEquals("file.gif", prepared.name)
    }

    @Test fun truncatedGifOrMalformedExtensionCannotFallBackToOriginal() {
        for (length in gif.indices) {
            assertTrue(runCatching { cleanGif(gif.copyOf(length)) }.isFailure)
        }
        val bad = header + byteArrayOf(33, -2, -1, 42) + image + end
        assertTrue(runCatching { privatePhotoDraft("x.gif", "image/gif", bad) }.exceptionOrNull() is MessengerFailure)
        assertTrue(runCatching { cleanGif(header + end) }.isFailure)
        assertNull(privatePhotoDraft("abc.txt", "text/plain", "text".encodeToByteArray()))
    }
}
