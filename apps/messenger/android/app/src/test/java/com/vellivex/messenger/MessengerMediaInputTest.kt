package com.vellivex.messenger

import android.Manifest
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun permissionReturnIsOneShotAndBoundToTheRequestingAccountRoomAndTime() {
        val state = MessengerPickerState()
        val request = MediaPermissionRequest("alice", "team", MessengerPick.Gif, at = 1000L)
        fun answer() {
            state.beginPermission(request)
            state.finishPermission(mapOf(request.permissions().first() to true), now = 1100L)
        }
        answer()
        assertNull(state.takePermissionReturn("bob", "team", 1150L))
        assertNull(state.takePermissionReturn("alice", "team", 1151L))
        answer()
        assertNull(state.takePermissionReturn("alice", "other", 1150L))
        answer()
        assertNull(state.takePermissionReturn("alice", "team", 1001L + 5 * 60_000L))
        answer()
        val returned = requireNotNull(state.takePermissionReturn("alice", "team", 1150L))
        assertEquals(MessengerPick.Gif, returned.pick)
        assertTrue(returned.granted)
        assertNull(state.takePermissionReturn("alice", "team", 1151L))
    }

    @Test fun cancelledUnrelatedAndClearedPermissionRepliesCannotRestoreAScreen() {
        val state = MessengerPickerState()
        val voice = MediaPermissionRequest("alice", "team", null, at = 1000L)
        val granted = mapOf(Manifest.permission.RECORD_AUDIO to true)
        state.beginPermission(voice)
        state.finishPermission(emptyMap(), now = 1001L)
        assertNull(state.permissionResult)
        state.beginPermission(voice)
        state.finishPermission(mapOf("unrelated" to true), now = 1002L)
        assertNull(state.permissionResult)
        state.beginPermission(voice)
        state.clear()
        assertThrows(MessengerFailure::class.java) { state.beginPermission(voice.copy(owner = "bob")) }
        state.finishPermission(granted, now = 1003L)
        assertNull(state.permissionResult)
        state.beginPermission(voice)
        state.finishPermission(granted, now = 1001L + 5 * 60_000L)
        assertNull(state.permissionResult)
        state.beginPermission(voice)
        state.finishPermission(mapOf(Manifest.permission.RECORD_AUDIO to false), now = 1004L)
        val denied = requireNotNull(state.takePermissionReturn("alice", "team", 1100L))
        assertNull(denied.pick)
        assertFalse(denied.granted)
    }
}
