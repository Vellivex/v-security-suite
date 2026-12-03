package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerMediaInputTest {
    @Test fun streamsAreBoundedEvenWithoutProviderSize() {
        val exact = ByteArray(MAX_ATTACHMENT_BYTES) { 7 }
        assertEquals(MAX_ATTACHMENT_BYTES, readBoundedMedia(ByteArrayInputStream(exact)).size)
        assertThrows(MessengerFailure::class.java) { readBoundedMedia((exact + 0).inputStream()) }
        assertThrows(MessengerFailure::class.java) { readBoundedMedia(byteArrayOf().inputStream()) }
        val stalled = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertThrows(MessengerFailure::class.java) { readBoundedMedia(stalled) }
    }

    @Test fun unsafeDisplayMetadataIsNormalizedAndOldPickerRoutingExpires() {
        assertEquals("note.txt", safeMediaName("../../private/no\u202ete.txt"))
        assertEquals("Attachment", safeMediaName(".."))
        assertEquals("image/gif", safeMediaMime("IMAGE/GIF; charset=binary"))
        assertEquals("application/octet-stream", safeMediaMime("image/*\n"))
        val request = MediaPickRequest("me", "room", at = 1000L)
        assertTrue(request.isCurrent(1000L))
        assertFalse(request.isCurrent(999L))
        assertFalse(request.isCurrent(1000L + 16 * 60_000L))
    }
}
