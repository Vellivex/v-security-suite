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

    // New groups are selected explicitly by the repository. Tests above
    // continue exercising the unmodified v2 format and creator forwarding.
    private fun directGroup(): String {
        val id = host.create("Independent", guests, direct = true)
        flush()
        for (guest in guests) {
            assertTrue(books.getValue(guest).groups().single().direct)
            books.getValue(guest).accept(id)
            flush()
        }
        assertTrue(host.groups().single().awaiting.isEmpty())
        for (book in books.values) {
            val group = book.groups().single()
            assertTrue(group.direct)
            assertEquals(books.keys, group.members.toSet())
            assertEquals(setOf(owner), group.admins)
        }
        return id
    }

    private fun PrivateRosterBook.takeFor(target: String): JSONObject {
        val item = nextOutgoing().single { it.peer == target }
        assertTrue(current(item))
        assertTrue(delivered(item))
        return JSONObject(item.content.toString())
    }

    @Test fun twoMembersExchangeAuthenticatedPostsWithCreatorUnavailable() {
        val id = directGroup()
        post(author, id, "Meet at five")
        val deliveries = author.nextOutgoing()
        assertEquals(setOf(owner,reader), deliveries.map { it.peer }.toSet())
        assertEquals(owner, deliveries.single { it.peer == reader }.authority)
        val copy = author.takeFor(reader)
        assertFalse(member.receive(owner,copy,now()))
        val altered = JSONObject(copy.toString())
        altered.getJSONObject(PRIVATE_ROSTER_FIELD).getJSONObject("post").put("sender",owner)
        assertFalse(member.receive(writer,altered,now()))
        assertTrue(member.receive(writer,copy,now()))
        assertFalse(member.receive(writer,copy,now()))
        assertTrue(host.groups().single().messages.isEmpty())
        assertEquals(setOf(owner),author.groups().single().unsent)
        assertFalse(author.groups().single().messages.single().confirmed)
        val receive = member.groups().single().messages.single()
        assertEquals(writer,receive.sender)
        assertEquals("Meet at five",receive.content.getString("body"))
        assertTrue(receive.confirmed)
        post(member,id,"Agreed")
        assertTrue(author.receive(reader,member.takeFor(writer),now()))
        assertTrue(host.groups().single().messages.isEmpty())
        assertTrue(host.receive(reader,member.takeFor(owner),now()))
        assertTrue(host.receive(writer,author.takeFor(owner),now()))
        assertTrue(host.outgoing().isEmpty())
        assertTrue(author.groups().single().messages.all { it.confirmed })
        assertEquals(setOf(writer,reader),host.groups().single().messages.map { it.sender }.toSet())
    }

    @Test fun directMembersRejectWrongRoleRevisionModeOrRecipientAndExpireWaitingCopies() {
        val id = directGroup()
        post(author,id,"Old roster")
        val held = author.nextOutgoing().single { it.peer == reader }
        val toHost = author.takeFor(owner)
        assertFalse(member.receive(writer,toHost,now()))
        val legacy = JSONObject(held.content.toString())
        legacy.getJSONObject(PRIVATE_ROSTER_FIELD).put("version",2).put("kind","relay")
        assertFalse(member.receive(writer,legacy,now()))
        host.readOnly(id,writer,true)
        assertEquals(guests.toSet(),host.groups().single().awaiting)
        assertTrue(member.receive(owner,host.takeFor(reader),now()))
        assertTrue(author.receive(owner,host.takeFor(writer),now()))
        assertFalse(host.receive(writer,toHost,now()))
        assertFalse(member.receive(writer,held.content,now()))
        val rewritten = JSONObject(held.content.toString())
        rewritten.getJSONObject(PRIVATE_ROSTER_FIELD).put("revision",member.groups().single().revision)
        assertFalse(member.receive(writer,rewritten,now()))
        assertFalse(author.current(held))
        assertTrue(author.groups().single().messages.single().uncertain)
        reject { post(author,id,"No longer allowed") }
        flush()
        assertTrue(host.groups().single().awaiting.isEmpty())
        val sent = now()
        member.post(id,body("Temporary"),sent,sent+1000L)
        assertEquals(2,member.pendingCount(sent))
        assertTrue(member.outgoing(sent+1000L).isEmpty())
        assertTrue(member.groups(sent+1000L).single().messages.isEmpty())
    }

    @Test fun aFutureMemberPostWaitsForTheExactCreatorSnapshotAndCannotReplay() {
        val id = host.create("Ordering",guests,direct = true)
        flush()
        member.accept(id)
        flush()
        author.accept(id)
        assertTrue(host.receive(writer,author.takeFor(owner),now()))
        val revision = host.takeFor(reader)
        assertTrue(author.receive(owner,host.takeFor(writer),now()))
        post(author,id,"Racing snapshot")
        val copy = author.takeFor(reader)
        assertTrue(member.receive(writer,copy,now()))
        assertTrue(member.groups().single().messages.isEmpty())
        assertFalse(member.receive(writer,copy,now()))
        assertTrue(member.receive(owner,revision,now()))
        assertEquals("Racing snapshot",member.groups().single().messages.single().content.getString("body"))
        assertFalse(member.receive(writer,copy,now()))
        assertFalse(member.receive(owner,revision,now()))
    }

    @Test fun retriesRequireIdenticalRosterAndAuthenticatedAcknowledgement() {
        val id = directGroup()
        host.readOnly(id,writer,true)
        val change = host.takeFor(reader)
        assertTrue(member.receive(owner,change,now()))
        val lost = member.takeFor(owner)
        assertFalse(host.receive(writer,lost,now()))
        assertTrue(host.groups().single().awaiting.contains(reader))
        host.retryRoster(id)
        val retry = host.takeFor(reader)
        val changed = JSONObject(retry.toString())
        val names = changed.getJSONObject(PRIVATE_ROSTER_FIELD).getJSONArray("members")
        names.put(0,"w@organiser")
        assertFalse(member.receive(owner,changed,now()))
        assertTrue(member.receive(owner,retry,now()))
        assertFalse(member.receive(owner,retry,now()))
        assertTrue(host.receive(reader,member.takeFor(owner),now()))
        assertFalse(host.receive(reader,lost,now()))
        assertEquals(setOf(writer),host.groups().single().awaiting)
        flush()
        assertTrue(host.groups().single().awaiting.isEmpty())
    }

    @Test fun onlyCurrentDelegatesCanRequestChangesAndCannotPromoteOrTargetAdmins() {
        val id = directGroup()
        reject { author.readOnly(id,reader,true) }
        host.admin(id,writer,true)
        flush()
        assertTrue(author.groups().single().admins.contains(writer))
        reject { author.admin(id,reader,true) }
        reject { author.remove(id,owner) }
        reject { author.readOnly(id,owner,true) }
        reject { author.remove(id,writer) }
        author.readOnly(id,reader,true)
        val request = author.takeFor(owner)
        val changed = JSONObject(request.toString())
        changed.getJSONObject(PRIVATE_ROSTER_FIELD).put("subject",owner)
        assertFalse(host.receive(writer,changed,now()))
        assertTrue(host.receive(writer,request,now()))
        assertFalse(host.receive(writer,request,now()))
        flush()
        assertTrue(reader in member.groups().single().readOnly)
        author.remove(id,reader)
        val delayed = author.takeFor(owner)
        host.admin(id,writer,false)
        assertFalse(host.receive(writer,delayed,now()))
        flush()
        assertTrue(reader in host.groups().single().members)
        host.admin(id,writer,true)
        flush()
        author.remove(id,reader)
        flush()
        assertTrue(member.groups().isEmpty())
        assertTrue(reader !in author.groups().single().members)
        post(author,id,"After removal")
        assertEquals(listOf(owner),author.nextOutgoing().map { it.peer })
    }

    @Test fun leavingOrBlockingCancelsUnsubmittedIndependentCopiesAndConsumesReplays() {
        val id = directGroup()
        post(author,id,"Delayed")
        val pending = author.nextOutgoing()
        post(member,id,"Blocked sender")
        val incoming = member.takeFor(writer)
        author.applyBlocks(setOf(reader))
        assertTrue(author.groups().single().paused)
        assertTrue(author.nextOutgoing().isEmpty())
        assertTrue(author.receive(reader,incoming,now()))
        author.applyBlocks(emptySet())
        assertFalse(author.receive(reader,incoming,now()))
        assertTrue(pending.none { author.current(it) })
        assertTrue(author.groups().single().messages.none { it.sender == reader })
        post(author,id,"New post")
        val cancelled = author.nextOutgoing()
        author.leave(id)
        assertTrue(cancelled.none { author.current(it) })
        assertEquals(owner,author.nextOutgoing().single().peer)
    }

    @Test fun independentGroupsAtCapacitySendExactlyNinetyNineCopiesFromAnyWriter() {
        val peers = List(99) { "@participant$it:test" }.associateWith { PrivateRosterBook.memory(it) }
        val id = host.create("Full",peers.keys.toList(),direct = true)
        val invites = host.nextOutgoing()
        assertTrue(host.delivered(invites))
        for (invite in invites) {
            val guest = peers.getValue(invite.peer)
            assertTrue(guest.receive(owner,invite.content,now()))
            guest.accept(id)
            assertTrue(host.receive(invite.peer,guest.takeFor(owner),now()))
        }
        val roster = host.nextOutgoing()
        assertTrue(host.delivered(roster))
        for (state in roster) {
            val guest = peers.getValue(state.peer)
            assertTrue(guest.receive(owner,state.content,now()))
            assertTrue(host.receive(state.peer,guest.takeFor(owner),now()))
        }
        assertTrue(host.groups().single().awaiting.isEmpty())
        val source = peers.keys.first()
        val sender = peers.getValue(source)
        post(sender,id,"No forwarding")
        val copies = sender.nextOutgoing()
        assertEquals(99,copies.size)
        assertEquals(peers.keys - source + owner,copies.map { it.peer }.toSet())
        for (copy in copies.filterNot { it.peer == owner }) {
            val recipient = peers.getValue(copy.peer)
            assertTrue(recipient.receive(source,copy.content,now()))
            assertEquals(source,recipient.groups().single().messages.single().sender)
        }
        assertTrue(host.groups().single().messages.isEmpty())
        assertTrue(sender.delivered(copies))
        assertTrue(sender.groups().single().messages.single().confirmed)
    }

    @Test fun keyViewsAreRetainedInsideTheProtectedPacketAndBoundToTheCurrentRoster() {
        val id = directGroup()
        val revision = author.groups().single().revision
        val digest = protectedDigest("Synthetic member directory")
        val keys = RosterKeyView(revision,digest)
        val text = body("Independent check")
        val sent = now()
        reject { author.post(id,withRosterKeys(text,RosterKeyView(revision-1,digest)),sent,sent+60_000L) }
        author.post(id,withRosterKeys(text,keys),sent,sent+60_000L)
        val packet = author.takeFor(reader)
        val wrong = JSONObject(packet.toString())
        wrong.getJSONObject(PRIVATE_ROSTER_FIELD).put("admission",77L)
        assertFalse(member.receive(writer,wrong,now()))
        val outer = JSONObject(packet.toString()).also { it.remove(PRIVATE_ROSTER_FIELD) }
        assertFalse(outer.toString().contains(digest))
        assertTrue(member.receive(writer,packet,now()))
        val received = member.groups().single().messages.single()
        assertEquals(digest,received.keyView?.digest)
        assertEquals(revision,checkNotNull(received.keyView).revision)
        assertEquals(2,received.content.length())
        assertEquals("Independent check",received.content.getString("body"))
        assertEquals(1,compareRosterViews(reader,member.groups().single(),keys,now()).matching)
    }

    @Test fun oneSubmittedCallInviteAllowsJoiningButRosterChangeRetiresAllCopiesAndProofs() {
        val id = directGroup()
        val group = author.groups().single()
        val sent = now()
        val scope = privateCallScope(id,owner,group.members,group.revision)
        val invite = PrivateCallInvite.create(scope,true,sent)
        val wrong = PrivateCallInvite.create(privateCallScope(id,owner,listOf(owner,writer),group.revision),true,sent)
        reject { author.post(id,wrong.content(),sent,wrong.expires) }
        reject { author.post(id,invite.content(),sent,invite.expires-1) }
        author.post(id,invite.content(),sent,invite.expires)
        assertFalse(invite.fits(author.groups().single(),writer))
        val delayed = author.nextOutgoing().single { it.peer == reader }
        assertTrue(host.receive(writer,author.takeFor(owner),now()))
        assertTrue(invite.fits(author.groups().single(),writer))
        assertTrue(invite.fits(host.groups().single(),owner))
        assertFalse(invite.fits(host.groups().single(),"@absent:test"))
        host.remove(id,reader)
        assertFalse(invite.fits(host.groups().single(),owner))
        assertTrue(author.receive(owner,host.takeFor(writer),now()))
        assertFalse(author.current(delayed))
        assertFalse(invite.fits(author.groups().single(),writer))
        reject { author.post(id,invite.content(),sent,invite.expires) }
        assertTrue(member.receive(owner,host.takeFor(reader),now()))
        assertFalse(member.receive(writer,delayed.content,now()))
        assertTrue(member.groups().isEmpty())
    }
}
