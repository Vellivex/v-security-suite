// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Only the transport supplies the authenticated sender. Exercise independent account stores. */
class MessengerPrivateRosterPolicyTest {
    private val owner = "@organiser:test"
    private val writer = "@writer:test"
    private val reader = "@reader:test"
    private val guests = listOf(reader, writer)
    private val books = (guests + owner).associateWith { PrivateRosterBook.memory(it) }
    private val host = books.getValue(owner)
    private val author = books.getValue(writer)
    private val member = books.getValue(reader)
    private fun body(text: String) = JSONObject().put("msgtype", "m.text").put("body", text)
    private fun now() = System.currentTimeMillis()
    private fun post(book: PrivateRosterBook, id: String, text: String) =
        book.post(id, body(text), now(), now() + 60_000L)
    private fun reject(operation: () -> Unit) {
        assertThrows(RuntimeException::class.java) { operation() }
    }

    private fun flush() {
        repeat(20) {
            var changed = false
            for ((source, book) in books) {
                for (delivery in book.outgoing()) {
                    if (!book.current(delivery)) continue
                    assertNotEquals(source, delivery.peer)
                    if (source != owner) assertEquals(owner, delivery.peer)
                    val copy = JSONObject(delivery.content.toString())
                    assertTrue(copy.has(PRIVATE_ROSTER_FIELD))
                    assertTrue(book.delivered(delivery))
                    books.getValue(delivery.peer).receive(source, copy, now())
                    changed = true
                }
            }
            if (!changed) return
        }
        fail("Private group deliveries never settled")
    }

    private fun joined(): String {
        val id = host.create("Planning", guests)
        flush()
        for (guest in guests) {
            val book = books.getValue(guest)
            assertEquals(PrivateRosterStatus.Invited, book.groups().single().status)
            reject { post(book, id, "Cannot post before accepting") }
            book.accept(id)
            flush()
        }
        for (book in books.values) {
            val current = book.groups().single()
            assertEquals(PrivateRosterStatus.Joined, current.status)
            assertEquals(books.keys, current.members.toSet())
            assertTrue(current.pending.isEmpty())
        }
        return id
    }

    @Test fun reservationsCountTowardsTheHundredIncludingTheCreator() {
        val peers = List(99) { "@participant$it:test" }
        reject { host.create("Overflow", peers + "@extra:test") }
        reject { host.create("Repeated", guests + reader) }
        reject { host.create("Self", guests + owner) }
        reject { host.create("Federated", guests + "@visitor:outside.test") }
        assertTrue(host.groups().isEmpty())
        assertTrue(host.outgoing().isEmpty())
        val id = host.create("One hundred", peers)
        val group = host.groups().single()
        assertEquals(setOf(owner), group.members.toSet())
        assertEquals(peers.toSet(), group.pending.toSet())
        assertEquals(peers.toSet(), host.outgoing().map { it.peer }.toSet())
        reject { host.invite(id, "@extra:test") }
        assertEquals(99, host.groups().single().pending.size)
        assertTrue(host.outgoing().none { it.peer == "@extra:test" })
    }

    @Test fun allNinetyNineRecipientsJoinAndReceiveTheirOwnCopy() {
        val accounts = List(99) { "@member$it:test" }.associateWith { PrivateRosterBook.memory(it) }
        val id = host.create("Full group", accounts.keys.toList())
        val invitations = host.outgoing()
        assertTrue(host.delivered(invitations))
        for (invite in invitations) {
            val guest = accounts.getValue(invite.peer)
            assertTrue(guest.receive(owner, invite.content, now()))
            guest.accept(id)
            val accepted = guest.outgoing().single()
            assertEquals(owner, accepted.peer)
            assertTrue(guest.delivered(accepted))
            assertTrue(host.receive(invite.peer, accepted.content, now()))
        }
        val joined = accounts.keys + owner
        assertEquals(100, joined.size)
        assertEquals(joined, host.groups().single().members.toSet())
        reject { host.invite(id, "@extra:test") }
        // Acceptances may be coalesced so peers receive the latest authoritative revision.
        val updates = host.outgoing()
        for (update in updates) {
            val peer = accounts.getValue(update.peer)
            assertTrue(peer.receive(owner, update.content, now()))
        }
        assertTrue(host.delivered(updates))
        post(host, id, "All members")
        val copies = host.outgoing()
        assertEquals(99, copies.size)
        assertEquals(accounts.keys, copies.map { it.peer }.toSet())
        for (copy in copies) {
            val peer = accounts.getValue(copy.peer)
            assertTrue(peer.receive(owner, copy.content, now()))
            val group = peer.groups().single()
            assertEquals(joined, group.members.toSet())
            assertEquals("All members", group.messages.single().content.getString("body"))
        }
    }

    @Test fun onlyCreatorCanChangeRolesAndMembersAndReadOnlyStillReceives() {
        val id = joined()
        reject { author.remove(id, reader) }
        reject { member.readOnly(id, writer, true) }
        reject { author.invite(id, "@new:test") }
        host.readOnly(id, reader, true)
        flush()
        assertTrue(reader in member.groups().single().readOnly)
        reject { post(member, id, "No permission") }
        post(author, id, "Shared plan")
        assertEquals(setOf(owner), author.outgoing().map { it.peer }.toSet())
        flush()
        for (book in listOf(host, member)) {
            val item = book.groups().single().messages.single()
            assertEquals(writer, item.sender)
            assertEquals("Shared plan", item.content.getString("body"))
        }
        host.readOnly(id, reader, false)
        flush()
        post(member, id, "Confirmed")
        flush()
        assertTrue(author.groups().single().messages.any {
            it.sender == reader && it.content.getString("body") == "Confirmed"
        })
    }

    @Test fun removalCancelsQueuedCopiesAndPreventsStaleSendingAndRejoining() {
        val id = joined()
        post(member, id, "Delayed submission")
        val delayed = member.outgoing().single()
        // Keep a copy on the wire while the creator advances to a new audience.
        assertTrue(member.delivered(delayed))
        post(host, id, "Queued before removal")
        val old = host.outgoing().first { it.peer == reader }
        host.remove(id, reader)
        assertFalse(host.current(old))
        flush()
        assertFalse(host.receive(reader, JSONObject(delayed.content.toString()), now()))
        assertTrue(member.groups().none { it.id == id })
        assertTrue(host.groups().single().members.none { it == reader })
        assertTrue(author.groups().single().members.none { it == reader })
        assertTrue(host.groups().single().messages.none {
            it.content.optString("body") == "Delayed submission"
        })
        post(host, id, "New audience")
        assertEquals(setOf(writer), host.outgoing().map { it.peer }.toSet())
        flush()
        assertTrue(author.groups().single().messages.any {
            it.sender == owner && it.content.optString("body") == "New audience"
        })
        assertTrue(member.groups().none { it.id == id })
    }

    @Test fun delayedAcceptanceAndPriorInviteCannotUndoRevocation() {
        val id = host.create("Planning", guests)
        val invitation = host.outgoing().single { it.peer == reader }
        flush()
        member.accept(id)
        val request = member.outgoing().single()
        assertTrue(member.delivered(request))
        host.remove(id, reader)
        flush()
        host.receive(reader, JSONObject(request.content.toString()), now())
        member.receive(owner, JSONObject(invitation.content.toString()), now())
        flush()
        val state = host.groups().single()
        assertFalse(reader in state.members || reader in state.pending)
        assertTrue(member.groups().none { it.id == id })
    }

    @Test fun expiryAppliesToPendingCopiesAsWellAsStoredMessages() {
        val id = joined()
        val sent = now()
        host.post(id, body("Expires in one hour"), sent, sent + 3_600_000L)
        assertEquals(2, host.outgoing().size)
        assertTrue(host.outgoing(sent + 3_600_000L).isEmpty())
        assertTrue(host.groups(sent + 3_600_000L).single().messages.isEmpty())
    }
}
