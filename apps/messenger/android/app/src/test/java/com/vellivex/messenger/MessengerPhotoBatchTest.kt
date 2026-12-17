package com.vellivex.messenger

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
