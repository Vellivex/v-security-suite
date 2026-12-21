package com.vellivex.messenger

import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MessengerPhotoBatchTest {
    private val alice = "@alice:test.invalid"
    private val bob = "@bob:test.invalid"
    private val room = MessengerRoom("!chat:test.invalid", "Bob", bob, MessengerMembership.Joined, true, true)
    private val target = PhotoSelection(alice, room, at = 100L)
    private val state = MessengerState(userId = alice, connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id)

    @Test fun pickerResultRequiresTheOriginalAccountAndVerifiedAudience() {
        assertTrue(target.current(300_100L))
        assertFalse(target.current(300_101L))
        assertFalse(target.current(99L))
        assertTrue(target.matches(state))
        assertFalse(target.matches(state.copy(userId = bob)))
        assertFalse(target.matches(state.copy(selectedRoomId = null)))
        for (other in listOf(room.copy(id = "elsewhere"), room.copy(peerId = alice), room.copy(selfNotes = true),
            room.copy(encrypted = false), room.copy(peerVerified = false), room.copy(canPost = false))) {
            assertFalse(target.matches(state.copy(rooms = listOf(other), selectedRoomId = other.id)))
        }
        val team = room.copy(isGroup = true, peerId = null, canReadHistory = true,
            members = listOf(alice, bob).map { MessengerGroupMember(it, MessengerMembership.Joined, true, "first") })
        val groupTarget = PhotoSelection(alice, team, at = 100L)
        assertTrue(groupTarget.matches(state.copy(rooms = listOf(team))))
        val rejoined = team.copy(members = team.members.map { it.copy(membershipEvent = "rejoined") })
        assertFalse(groupTarget.matches(state.copy(rooms = listOf(rejoined))))
    }

    @Test fun pickerDrainsOutstandingReplyAcrossAccountClear() {
        val route = PhotoPickerRoute()
        route.start(target)
        route.clear()
        assertThrows(MessengerFailure::class.java) { route.start(PhotoSelection(bob, room, at = 101L)) }
        route.finish(emptyList())
        assertNull(route.result)
        route.start(target)
        route.finish(emptyList())
        assertNull(route.result)
    }

    @Test fun limitsAndViewOnceProtectCaptionsAndSelfNotes() {
        assertThrows(IllegalArgumentException::class.java) { BatchPhoto(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { BatchPhoto(ByteArray(BATCH_JPEG_LIMIT + 1)) }
        assertThrows(IllegalArgumentException::class.java) { PhotoBatch(target, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { PhotoBatch(target, List(11) { BatchPhoto(byteArrayOf(1)) }) }
        val photo = BatchPhoto(byteArrayOf(1))
        val batch = PhotoBatch(target, listOf(photo))
        val limit = "é".repeat(512)
        assertTrue(photo.updateCaption(limit))
        assertFalse(photo.updateCaption("invalid\u202e"))
        assertFalse(photo.updateCaption(limit + "a"))
        assertEquals(limit, photo.caption)
        assertThrows(IllegalArgumentException::class.java) { batch.setOnce(true) }
        assertTrue(photo.updateCaption(""))
        batch.setOnce(true)
        assertTrue(batch.viewOnce)
        val notes = PhotoBatch(PhotoSelection(alice, room.copy(selfNotes = true), at = 100L), listOf(photo))
        assertThrows(IllegalArgumentException::class.java) { notes.setOnce(true) }
    }

    @Test fun partialDeliveryRetainsOnlyUnconfirmedPhotosInTheirReviewedOrder() = runBlocking {
        val first = BatchPhoto(byteArrayOf(1)).apply { updateCaption(" one ") }
        val second = BatchPhoto(byteArrayOf(2)).apply { updateCaption("two") }
        val third = BatchPhoto(byteArrayOf(3))
        val batch = PhotoBatch(target, listOf(first, second, third))
        batch.move(1, 0)
        val attempted = mutableListOf<String>()
        val payloads = mutableListOf<ByteArray>()
        assertEquals(1, batch.deliver { bytes, text, once ->
            assertFalse(once)
            attempted += "${bytes.first()} $text"
            payloads += bytes
            bytes.first().toInt() == 2
        })
        assertEquals(listOf("2 two", "1 one"), attempted)
        assertTrue(payloads.all { it.first().toInt() == 0 })
        assertEquals(0, second.jpeg.first().toInt())
        assertEquals("", second.caption)
        assertEquals(listOf(first, third), batch.remaining)
        batch.discard(1)
        assertEquals(0, third.jpeg.first().toInt())
        assertEquals(1, batch.deliver { bytes, text, _ -> bytes.first().toInt() == 1 && text == "one" })
        assertTrue(batch.remaining.isEmpty())
        assertEquals(0, first.jpeg.first().toInt())
    }

    @Test fun editedPixelsReplaceOnlyTheSelectedItemAndStayWithTheirCaptionOnRetry() = runBlocking {
        val original = BatchPhoto(byteArrayOf(1, 2)).apply { updateCaption("Do not lose this caption") }
        val other = BatchPhoto(byteArrayOf(7)).apply { updateCaption("second") }
        val batch = PhotoBatch(target, listOf(original, other))
        val edited = byteArrayOf(3, 4)
        assertTrue(batch.applyEdit(0, original, edited))
        assertTrue(original.jpeg.all { it == 0.toByte() })
        assertEquals("", original.caption)
        assertSame(other, batch.remaining[1])
        assertArrayEquals(byteArrayOf(7), other.jpeg)
        assertEquals("Do not lose this caption", batch.remaining.first().caption)
        assertSame(edited, batch.remaining.first().jpeg)
        batch.move(0, 1)
        val attempted = mutableListOf<String>()
        assertEquals(1, batch.deliver { data, caption, once ->
            assertFalse(once)
            attempted += "${data.first()} $caption"
            data.first().toInt() == 7
        })
        assertEquals(listOf("7 second", "3 Do not lose this caption"), attempted)
        assertSame(edited, batch.remaining.single().jpeg)
        assertEquals(1, batch.deliver { data, caption, _ ->
            assertArrayEquals(byteArrayOf(3, 4), data)
            assertEquals("Do not lose this caption", caption)
            true
        })
        assertTrue(edited.all { it == 0.toByte() })
        assertTrue(batch.remaining.isEmpty())
    }

    @Test fun staleOrOversizedEditsAreWipedAndCannotChangeAnotherPhotoOrAnUpload() = runBlocking {
        val first = BatchPhoto(byteArrayOf(7))
        val second = BatchPhoto(byteArrayOf(8))
        val batch = PhotoBatch(target, listOf(first, second))
        assertThrows(IllegalArgumentException::class.java) { PhotoBatch(target, listOf(first, BatchPhoto(first.jpeg))) }
        batch.setOnce(true)
        fun rejected(data: ByteArray) {
            assertFalse(batch.applyEdit(0, first, data))
            assertTrue(data.all { it == 0.toByte() })
        }
        assertFalse(batch.applyEdit(0, first, second.jpeg))
        assertEquals(8, second.jpeg.first().toInt())
        rejected(ByteArray(BATCH_JPEG_LIMIT + 1) { 5 })
        batch.move(0, 1)
        rejected(byteArrayOf(6))
        batch.move(1, 0)
        assertEquals(0, batch.deliver { payload, caption, once ->
            rejected(byteArrayOf(4))
            assertArrayEquals(byteArrayOf(7), payload)
            assertEquals("", caption)
            assertTrue(once)
            false
        })
        assertTrue(batch.applyEdit(0, first, byteArrayOf(3)))
        assertTrue(batch.viewOnce)
        rejected(byteArrayOf(9))
        assertEquals(3, batch.remaining.first().jpeg.first().toInt())
        batch.clear()
        rejected(byteArrayOf(8))
        assertTrue(batch.remaining.isEmpty())
    }

    @Test fun drawingIsBoundedAndClippedToThePhoto() {
        val start = Offset(1f, 2f)
        var points = listOf(start)
        repeat(3000) { points = extendPhotoStroke(points, Offset(it.toFloat(), it / 2f)) }
        assertTrue(points.size in 2..512)
        assertEquals(start, points.first())
        assertEquals(Offset(2999f, 1499.5f), points.last())
        val stroke = requireNotNull(photoStroke(640, 360, points, PhotoInk.Blue))
        assertEquals(PhotoTool.Draw, stroke.tool)
        assertEquals(PhotoInk.Blue, stroke.ink)
        assertEquals(Offset(640f, 360f), stroke.points.last())
        assertTrue(stroke.points.all { it.x in 0f..640f && it.y in 0f..360f })
        assertNull(photoStroke(100, 100, listOf(start, Offset(Float.POSITIVE_INFINITY, 0f)), PhotoInk.White))
        assertNull(photoStroke(100, 100, listOf(start, start), PhotoInk.Black))
        assertNull(photoStroke(0, 100, points, PhotoInk.Black))
        assertNull(photoStroke(100, 100, List(513) { start }, PhotoInk.Black))
        assertNull(changeArea(PhotoTool.Draw, 80, 80, 1f, 2f, 30f, 30f))
    }

    @Test fun cancellationStopsAtOnePhotoAndWipesTheUploadBuffer() {
        val photos = List(3) { BatchPhoto(byteArrayOf(9)) }
        val batch = PhotoBatch(target, photos)
        batch.setOnce(true)
        val payloads = mutableListOf<ByteArray>()
        assertThrows(CancellationException::class.java) {
            runBlocking { batch.deliver { bytes, caption, once ->
                assertTrue(once)
                assertEquals("", caption)
                payloads += bytes
                throw CancellationException()
            } }
        }
        assertEquals(1, payloads.size)
        assertEquals(0, payloads.first().first().toInt())
        batch.clear()
        assertTrue(photos.all { it.jpeg.first().toInt() == 0 })
    }
}
