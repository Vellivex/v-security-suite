package com.vellivex.messenger

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerPrivateGroupsTest {
    private val owner = "@owner:example.test"
    private fun contact(n: Int) = MessengerRoom("!r$n:example.test", "Contact $n", "@c$n:example.test",
        MessengerMembership.Joined, true, true, contactKeyRevision = ContactKeyRevision("r$n"))
    private val rooms = listOf(contact(1), contact(2))
    private val peer = rooms.first().peerId!!
    private val current = MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced, rooms = rooms)
    private val group = PrivateThread.create(owner, "Friends", rooms)!!
    private val post = PrivateThreadPost(group)
    private val text = "See you soon"
    private fun wire() = post.content(owner, peer, text, ChatExpiry.Hour)!!
    private fun read(o: JSONObject, receiver: String = peer, sender: String = owner) =
        readThreadPost(o, receiver, owner, sender, group.prefix() + text)

    @Test fun hundredMembersRoundTripWithoutAnyPlaintextBodyOrUnboundedGroup() {
        val targets = (1..99).map { contact(it) }
        val all = PrivateThread.create(owner, "Everyone", targets)!!
        assertEquals(100, all.members.size)
        assertTrue(all.covers(owner, targets.reversed()))
        assertFalse(all.covers(owner, targets.drop(1)))
        val data = PrivateThreadPost(all)
        val encoding = JSONObject(data.content(owner, peer, "hello", ChatExpiry.Day).toString())
        val timed = parseTimedText(encoding, 1_000L)!!
        assertEquals(all.prefix() + "hello", timed.text)
        assertEquals(1_000L + ChatExpiry.Day.millis, timed.expiresAt)
        assertEquals(TIMED_FALLBACK, encoding.getString("body"))
        assertEquals(data, readThreadPost(encoding, peer, owner, owner, timed.text))
        assertNull(PrivateThread.create(owner, "Too many", targets + contact(100)))
        assertNull(PrivateThread.create(owner, "Too few", targets.take(1)))
        assertNull(PrivateThread.create(owner, "Repeated", rooms + contact(1)))
        assertNull(PrivateThread.create(owner, "Bad" + '\u202E' + "title", rooms))
        assertNull(PrivateThread.create(owner, "Other", rooms + contact(3).copy(peerId = "@visitor:elsewhere.test")))
        assertNull(data.content(owner, peer, "x".repeat(4096), ChatExpiry.Hour))
        assertNull(data.content(owner, peer, "||hidden||", ChatExpiry.Hour))
    }

    @Test fun rejectsChangedEnvelopeSenderRecipientAndControlMessages() {
        assertEquals(post, read(wire()))
        assertNull(read(wire(), "@other:example.test"))
        assertNull(read(wire(), peer, "@other:example.test"))
        assertNull(read(wire().put("m.relates_to", JSONObject())))
        assertNull(read(wire().put(FORWARDED_FIELD, true)))
        assertNull(read(wire().put(VIEW_ONCE_FIELD, true)))
        for ((field, value) in listOf("version" to "1", "id" to "short", "post" to "",
            "creator" to "@other:example.test", "title" to "Another group",
            "members" to JSONArray(group.members.reversed()), "members" to JSONArray(group.members + peer),
            "members" to JSONArray(group.members + 3))) {
            val message = wire()
            message.getJSONObject(PRIVATE_THREAD_FIELD).put(field, value)
            assertNull(field, read(message))
        }
        assertFalse(post.toString().contains(owner))
        assertFalse(group.toString().contains(group.title))
    }

    private fun row(source: MessengerRoom, sender: String = owner, content: PrivateThreadPost = post,
        copyText: String = text, expires: Long = 5_000L) = PrivateThreadRow(content, source,
            MessengerMessage("$" + source.id, sender, content.thread.prefix() + copyText, 1_000L,
                sender == owner, if (sender == owner) MessengerDelivery.Sent else MessengerDelivery.Received,
                expiresAt = expires))

    @Test fun requiresOriginalCreatorAndExactRosterAndCombinesOnlyIdenticalCopies() {
        val first = row(rooms[0])
        val second = row(rooms[1], expires = 4_000L)
        val response = row(rooms[0], peer, PrivateThreadPost(group), "OK")
        assertTrue(privateThreads(listOf(response)).isEmpty())
        val unique = privateThreads(listOf(first, second, response)).getValue(group)
        assertEquals(2, unique.size)
        assertTrue(second in unique)
        assertTrue(response in unique)
        assertTrue(privateThreads(listOf(first, row(rooms[1], copyText = "Different"))).isEmpty())
        val replacement = group.copy(members = (group.members + contact(3).peerId!!).sorted())
        assertTrue(privateThreads(listOf(first, row(rooms[0], peer, PrivateThreadPost(replacement)))).isEmpty())
        assertEquals(rooms, current.threadRecipients(owner, group))
        assertNull(current.copy(rooms = rooms + contact(1).copy(id = "!duplicate")).threadRecipients(owner, group))
        assertNull(current.copy(rooms = rooms.take(1)).threadRecipients(owner, group))
        assertNull(current.copy(rooms = rooms.map { it.copy(peerVerified = false) }).threadRecipients(owner, group))
    }

    @Test fun groupViewRespectsLocalPrivacyAndKeyChanges() {
        val room = rooms.first()
        val r = row(room, peer)
        val policy = MessengerSafetyPolicy()
        assertTrue(r.visible(current, owner, policy, 4_999L))
        assertFalse(r.visible(current, owner, policy, 5_000L))
        assertFalse(r.visible(current, owner, policy.phoneBlock(peer, false, true), 2_000L))
        assertFalse(r.visible(current, owner, policy.copy(hidden = mapOf(room.id to setOf(r.message.id))), 2_000L))
        val replaced = current.copy(rooms = rooms.map { it.copy(contactKeyRevision = ContactKeyRevision("changed")) })
        assertFalse(r.visible(replaced, owner, policy, 2_000L))
        assertFalse(r.visible(current.copy(userId = peer), owner, policy, 2_000L))
        assertFalse(r.visible(current.copy(selectedRoomId = room.id), owner, policy, 2_000L))
        for (bad in listOf(r.message.copy(waitingForRead = true), r.message.copy(edited = true),
            r.message.copy(forwarded = true), r.message.copy(replyToId = "other"), r.message.copy(own = true))) {
            assertFalse(PrivateThreadRow(post, room, bad).visible(current, owner, policy, 2_000L))
        }
        assertNull(inboxProjection(owner, room, r.message, policy, false, 2_000L))
        assertFalse(r.message.eligibleForHistory())
    }

    @Test fun explicitWriteLimitsWaitOutsideTheGateAndStopOnAnUnknownResult() = runBlocking<Unit> {
        var submitted = 0
        val waits = mutableListOf<Long>()
        assertTrue(sendWithCopyLimit({ true }, { waits.add(it) }) { refused ->
            submitted++
            when (submitted) {
                1 -> { refused(25uL); false }
                2 -> { refused(7_100uL); false }
                else -> true
            }
        })
        assertEquals(listOf(5_200L, 7_300L), waits)
        assertEquals(3, submitted)
        submitted = 0
        assertFalse(sendWithCopyLimit({ true }, { fail("No retry after an ambiguous result") }) { submitted++; false })
        assertEquals(1, submitted)
        assertFalse(sendWithCopyLimit({ true }, { fail("Never truncate a long retry requirement") }) { refused ->
            refused(ULong.MAX_VALUE)
            false
        })
    }

    @Test fun closingTheBatchOrChangingIdentityDuringBackoffPreventsTheNextSend() = runBlocking<Unit> {
        var active = true
        var count = 0
        assertFalse(sendWithCopyLimit({ active }, { active = false }) { refused ->
            count++
            refused(null)
            false
        })
        assertEquals(1, count)
        count = 0
        assertFalse(sendWithCopyLimit({ true }, { }) { refused ->
            count++
            refused(0uL)
            false
        })
        assertEquals(3, count)
    }
}
