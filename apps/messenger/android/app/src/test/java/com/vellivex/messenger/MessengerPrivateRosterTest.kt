// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

// memory() serializes and reopens the encrypted store's plaintext *format*
// after every transaction. No Android service or real user identity is used.
class MessengerPrivateRosterTest {
    private val hostId = "@host:example.test"
    private val host = PrivateRosterBook.memory(hostId)
    private val aliceId = "@alice:example.test"
    private val alice = PrivateRosterBook.memory(aliceId)
    private val bobId = "@bob:example.test"
    private val bob = PrivateRosterBook.memory(bobId)
    private val now = 1_800_000_000_000L
    private val until = now + 3_600_000L

    private fun text(value: String) = JSONObject().put("msgtype", "m.text").put("body", value)
    private fun PrivateRosterBook.write(id: String, value: String) = post(id, text(value), now, until)
    private fun PrivateRosterBook.take(peer: String): JSONObject {
        val copy = nextOutgoing(now).single { it.peer == peer }
        assertTrue(current(copy, now))
        assertTrue(delivered(copy))
        assertFalse(current(copy, now))
        return JSONObject(copy.content.toString())
    }

    private fun join(book: PrivateRosterBook, peer: String, id: String) {
        assertTrue(book.receive(hostId, host.take(peer), now))
        book.accept(id)
        val request = book.take(hostId)
        assertTrue(host.receive(peer, request, now))
        assertFalse(host.receive(peer, request, now))
    }

    @Test fun prematureRelaysStayHiddenUntilTheirMatchingStateAndReplaysRemainInert() {
        val id = host.create("  Film club  ", listOf(aliceId, bobId))
        join(alice, aliceId, id)
        assertEquals("Film club", alice.groups(now).single().title)
        val initial = host.take(aliceId)
        host.write(id, "One")
        host.write(id, "Two")
        val one = host.take(aliceId)
        val two = host.take(aliceId)
        assertEquals(until, privateRosterExpiry(one, now))
        assertTrue(alice.receive(hostId, two, now))
        assertFalse(alice.receive(hostId, two, now))
        assertTrue(alice.groups(now).single().messages.isEmpty())
        assertTrue(alice.receive(hostId, initial, now))
        assertFalse(alice.receive(hostId, initial, now))
        assertEquals("Two", alice.groups(now).single().messages.single().content.getString("body"))
        assertTrue(alice.receive(hostId, one, now))
        assertFalse(alice.receive(hostId, one, now))
        assertEquals(setOf("One", "Two"), alice.groups(now).single().messages.map { it.content.getString("body") }.toSet())
        // Neither an invitation nor a later membership update confers past history.
        join(bob, bobId, id)
        assertTrue(bob.receive(hostId, host.take(bobId), now))
        assertTrue(bob.groups(now).single().messages.isEmpty())
        assertFalse(bob.receive(hostId, one, now))
        assertTrue(alice.groups(until).single().messages.isEmpty())
        assertFalse(alice.receive(hostId, one, now))
    }

    @Test fun unexpectedSourceRoleBodyOrDestinationCannotCreateAGroupOrConfirmAPost() {
        val id = host.create("Project", listOf(aliceId, bobId))
        val invite = host.take(aliceId)
        assertFalse(alice.receive(bobId, invite, now))
        assertFalse(bob.receive(hostId, invite, now))
        assertFalse(host.receive(hostId, invite, now))
        assertTrue(alice.receive(hostId, invite, now))
        assertEquals(listOf(hostId), alice.groups(now).single().members)
        assertFalse(invite.toString().contains(bobId))
        alice.accept(id)
        assertTrue(host.receive(aliceId, alice.take(hostId), now))
        assertTrue(alice.receive(hostId, host.take(aliceId), now))
        alice.write(id, "Authentic")
        val post = alice.take(hostId)
        val altered = JSONObject(post.toString())
        altered.getJSONObject(PRIVATE_ROSTER_FIELD).getJSONObject("post").put("sender", hostId)
        assertFalse(host.receive(aliceId, altered, now))
        assertFalse(host.receive(bobId, post, now))
        assertTrue(host.groups(now).single().messages.isEmpty())
        assertTrue(host.receive(aliceId, post, now))
        assertFalse(host.receive(aliceId, post, now))
        val reply = host.take(aliceId)
        val tampered = JSONObject(reply.toString())
        tampered.getJSONObject(PRIVATE_ROSTER_FIELD).getJSONObject("post").getJSONObject("body").put("body", "Changed")
        assertFalse(alice.receive(hostId, tampered, now))
        assertFalse(alice.groups(now).single().messages.single().confirmed)
        assertTrue(alice.receive(hostId, reply, now))
        assertTrue(alice.groups(now).single().messages.single().confirmed)
        val visible = alice.groups(now).single()
        visible.messages.single().content.put("body", "Mutated snapshot")
        assertEquals("Authentic", alice.groups(now).single().messages.single().content.getString("body"))
        val publicPart = JSONObject(reply.toString()).also { it.remove(PRIVATE_ROSTER_FIELD) }.toString()
        for (secret in listOf(id, "Project", hostId, aliceId, "Authentic")) assertFalse(publicPart.contains(secret))
    }

    @Test fun changingAudienceCannotRetroactivelyAuthoriseAnOfflinePost() {
        val id = host.create("Trip", listOf(aliceId, bobId))
        join(alice, aliceId, id)
        val oldState = host.take(aliceId)
        assertTrue(alice.receive(hostId, oldState, now))
        alice.write(id, "Only for the original audience")
        val stale = alice.nextOutgoing(now).single()
        join(bob, bobId, id)
        assertFalse(host.receive(aliceId, stale.content, now))
        assertTrue(alice.receive(hostId, host.take(aliceId), now))
        assertFalse(alice.current(stale, now))
        assertFalse(alice.receive(hostId, oldState, now))
        assertTrue(alice.groups(now).single().messages.isEmpty())
        assertTrue(host.groups(now).single().messages.isEmpty())
    }

    @Test fun aReinvitationRequiresFreshConsentAndRetiresThePreviousTicket() {
        val id = host.create("Home", listOf(aliceId))
        join(alice, aliceId, id)
        val oldState = host.take(aliceId)
        assertTrue(alice.receive(hostId, oldState, now))
        host.write(id, "Old")
        val delayed = host.take(aliceId)
        host.remove(id, aliceId)
        val revoke = host.take(aliceId)
        host.invite(id, aliceId)
        val fresh = host.take(aliceId)
        assertTrue(alice.receive(hostId, fresh, now))
        assertFalse(alice.receive(hostId, revoke, now))
        assertFalse(alice.receive(hostId, oldState, now))
        assertEquals(PrivateRosterStatus.Invited, alice.groups(now).single().status)
        alice.accept(id)
        assertTrue(host.receive(aliceId, alice.take(hostId), now))
        assertTrue(alice.receive(hostId, host.take(aliceId), now))
        assertFalse(alice.receive(hostId, delayed, now))
        assertTrue(alice.groups(now).single().messages.isEmpty())
        alice.leave(id)
        assertFalse(alice.receive(hostId, fresh, now))
        assertTrue(host.receive(aliceId, alice.take(hostId), now))
        assertEquals(listOf(hostId), host.groups(now).single().members)
    }

    @Test fun invalidLabelsAndUnprotectedOrMalformedPayloadsNeverEnterTheQueue() {
        for (title in listOf(PRIVATE_GROUP_NAME, SELF_ROOM_TITLE, " ", "x\u202Ey", "X".repeat(GROUP_MAX_NAME_LENGTH + 1))) {
            assertThrows(IllegalArgumentException::class.java) { host.create(title, listOf(aliceId)) }
        }
        val id = host.create("Q".repeat(GROUP_MAX_NAME_LENGTH), listOf(aliceId))
        join(alice, aliceId, id)
        host.take(aliceId)
        for (bad in listOf(text(" "), text("X".repeat(8193)), text("Extra").put(PRIVATE_ROSTER_FIELD, true),
            text("Plain").put("url", "https://example.test/forbidden"), text("Unknown").put("extra", true))) {
            assertThrows(IllegalArgumentException::class.java) { host.post(id, bad, now, until) }
        }
        assertThrows(IllegalArgumentException::class.java) { host.post(id, text("Expired"), now, now) }
        assertThrows(IllegalArgumentException::class.java) { host.post(id, text("Too long"), now, now + 28L * 86_400_000 + 1) }
        assertEquals(0, host.pendingCount(now))
    }

    @Test fun concurrentHundredMemberEnrolmentCoalescesAndAStalledOutboxCannotBlockRevocation() {
        val ids = List(99) { "@participant$it:example.test" }
        val id = host.create("Full attendance", ids)
        val invitations = host.nextOutgoing(now)
        assertTrue(host.delivered(invitations))
        val pool = Executors.newFixedThreadPool(6)
        try {
            val work = invitations.map { invite -> Callable {
                val guest = PrivateRosterBook.memory(invite.peer)
                check(guest.receive(hostId, invite.content, now))
                guest.accept(id)
                val request = guest.take(hostId)
                host.receive(invite.peer, request, now) && !host.receive(invite.peer, request, now)
            } }
            assertTrue(pool.invokeAll(work).all { it.get() })
        } finally { pool.shutdownNow() }
        val roster = host.groups(now).single()
        assertEquals(100, roster.members.size)
        assertTrue(roster.pending.isEmpty())
        assertEquals(99, host.pendingCount(now))
        assertTrue(host.delivered(host.nextOutgoing(now)))
        // Simulate all 99 devices being unreachable. Buffer one payload per
        // post. Sending must stop cleanly when storage fills, without silently
        // expelling a recipient or losing a queued copy.
        val large = "A".repeat(8192)
        var accepted = 0
        for (i in 1..100) {
            try { host.write(id, large); accepted++ }
            catch (_: IllegalStateException) { break }
        }
        assertTrue(accepted in 60..99)
        assertEquals(accepted * 99, host.pendingCount(now))
        assertEquals(accepted, host.groups(now).single().messages.size)
        val first = host.nextOutgoing(now)
        assertEquals(99, first.size)
        val removed = first.first()
        host.remove(id, removed.peer)
        assertFalse(host.current(removed, now))
        assertEquals(99, host.groups(now).single().members.size)
        val next = host.nextOutgoing(now)
        assertEquals(99, next.size)
        val notice = next.single { it.peer == removed.peer }
        assertEquals("revoke", notice.content.getJSONObject(PRIVATE_ROSTER_FIELD).getString("kind"))
        assertFalse(notice.content.toString().contains(large))
        assertTrue(host.delivered(next))
        assertEquals(accepted * 98, host.pendingCount(now))
        assertTrue(host.nextOutgoing(now).none { it.peer == removed.peer })
        assertEquals(0, host.pendingCount(until))
        assertTrue(host.groups(until).single().messages.isEmpty())
    }
}
