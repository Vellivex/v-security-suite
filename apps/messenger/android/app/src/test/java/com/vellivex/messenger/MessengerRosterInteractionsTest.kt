// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class MessengerRosterInteractionsTest {
    private val host = "@creator:example.test"
    private val first = "@first:example.test"
    private val second = "@second:example.test"
    private val group = PrivateRoster(UUID.randomUUID().toString(), host, "Hidden group",
        listOf(host, first, second), emptyList(), emptySet(), PrivateRosterStatus.Joined,
        emptyList(), 2L, direct = true)
    private val now = 1_800_000_000_000L
    private val deadline = now + 60_000L
    private val server = "example.test"
    private fun post(sender: String, content: JSONObject, at: Long = now, expires: Long = deadline, seq: Long = 1L) =
        PrivateRosterMessage(UUID.randomUUID().toString(), sender, content, at, expires, sequence = seq)
    private val original = post(first, rosterText("Keep this only in the original."))

    @Test fun replyIsAnAuthorBoundReferenceAndNeverIncludesTheOriginalText() {
        val ref = original.reference()
        val body = rosterText("I agree", ref)
        assertTrue(privatePayloadAllowed(body, server, now))
        assertFalse(body.toString().contains(original.content.getString("body")))
        assertEquals(ref, rosterInteraction(body, server)?.target)
        assertFalse(ref.toString().contains(first))
        val reply = post(second, body, expires = deadline + 60_000L)
        val entry = reply.reference()
        val active = rosterTimeline(listOf(reply, original), server, now)
        assertEquals(original, active.quotes[entry])
        val expired = rosterTimeline(listOf(original, reply), server, deadline)
        assertEquals(listOf(reply), expired.rows)
        assertTrue(expired.quotes.isEmpty())
        val differentAuthor = original.copy(sender = host)
        assertTrue(rosterTimeline(listOf(differentAuthor, reply), server, now).quotes.isEmpty())
        assertTrue(rosterTimeline(listOf(reply), server, now).quotes.isEmpty())
    }

    @Test fun newestAuthenticatedReactionWinsWithoutRelyingOnArrivalOrWallClockOrder() {
        val key = original.reference()
        fun react(actor: String, seq: Long, emoji: String) =
            post(actor, rosterReaction(key, emoji), at = now - seq, seq = seq)
        val old = react(host, 1L, "👍")
        val updated = react(host, 2L, "🎉")
        val other = react(second, 1L, "👍")
        val withdrawn = react(host, 3L, "")
        val rows = listOf(updated, other, original, old)
        assertEquals(listOf(original), rosterTimeline(rows, server, now).rows)
        assertEquals(mapOf(host to "🎉", second to "👍"), rosterTimeline(rows, server, now).reactions[key])
        assertEquals(mapOf(second to "👍"), rosterTimeline(listOf(withdrawn) + rows, server, now).reactions[key])
        assertTrue(rosterTimeline(rows, server, deadline).reactions.isEmpty())
        assertTrue(rosterTimeline(listOf(old, updated), server, now).reactions.isEmpty())
        assertTrue(rosterTimeline(listOf(original, old.copy(expires = deadline + 1)), server, now).reactions.isEmpty())
        assertTrue(rosterTimeline(listOf(original, updated.copy(uncertain = true)), server, now).reactions.isEmpty())
    }

    @Test fun controlsCannotSmuggleTextKeysOrActors() {
        fun reaction() = rosterReaction(original.reference(), "👍")
        fun reject(content: JSONObject) {
            assertNull(rosterInteraction(content, server))
            assertFalse(privatePayloadAllowed(content, server, now))
        }
        reject(reaction().put("body", "Hidden text"))
        reject(reaction().put(PRIVATE_CALL_FIELD, JSONObject()))
        reject(reaction().put("msgtype", "m.image"))
        reject(rosterText("x".repeat(8193), original.reference()))
        reject(rosterText("  ", original.reference()))
        reject(rosterText("answer", RosterTarget(first, "bad id")))
        reject(rosterText("answer", RosterTarget("@other:another.test", original.id)))
        reject(rosterText("answer", RosterTarget(" $first ", original.id)))
        reject(reaction().also { it.getJSONObject(PRIVATE_INTERACTION).put("actor", second) })
        reject(reaction().also { it.getJSONObject(PRIVATE_INTERACTION).put("reaction", 0) })
        reject(reaction().also { it.getJSONObject(PRIVATE_INTERACTION).put("reaction", "👍\u202etext") })
        reject(reaction().also { it.getJSONObject(PRIVATE_INTERACTION).put("file", "secret") })
        assertThrows(IllegalArgumentException::class.java) { rosterReaction(original.reference(), "not an emoji") }
        assertTrue(privatePayloadAllowed(rosterText("plain"), server, now))
    }

    @Test fun bookRechecksTargetBeforeAcceptingTheGesture() {
        val reaction = rosterReaction(original.reference(), "👍")
        val reply = rosterText("yes", original.reference())
        fun allowed(body: JSONObject, post: PrivateRosterMessage = original, at: Long = now,
            until: Long = deadline, members: List<String> = group.members) =
            privateInteractionAllowed(body, members, listOf(post), at, until)
        assertTrue(allowed(reply, until = deadline + 1000))
        assertTrue(allowed(reaction))
        assertFalse(allowed(reply, members = listOf(host, second)))
        assertFalse(allowed(reply, at = deadline, until = deadline + 1))
        assertFalse(allowed(reaction, until = deadline - 1))
        assertFalse(allowed(reaction, until = deadline + 1))
        assertFalse(allowed(reaction, original.copy(uncertain = true)))
        assertFalse(allowed(reply, original.copy(content = reaction)))
        assertFalse(allowed(reply, original.copy(content = rosterText("call").put(PRIVATE_CALL_FIELD, JSONObject()))))
        assertFalse(privateInteractionAllowed(reply, group.members, emptyList(), now, deadline))
    }

    @Test fun directGroupInteractionSurvivesTransportAndWithdrawalOnAllPhones() {
        val books = group.members.associateWith { PrivateRosterBook.memory(it) }
        fun deliver() {
            repeat(20) {
                var activity = false
                for ((sender, book) in books) for (delivery in book.outgoing(now)) {
                    if (!book.current(delivery, now)) continue
                    val packet = JSONObject(delivery.content.toString())
                    assertTrue(book.delivered(delivery))
                    assertTrue(books.getValue(delivery.peer).receive(sender, packet, now))
                    activity = true
                }
                if (!activity) return
            }
            fail("Unexpected delivery cycle")
        }
        val id = books.getValue(host).create("Synthetic", listOf(first, second), direct = true)
        deliver()
        for (member in listOf(first, second)) {
            books.getValue(member).accept(id)
            deliver()
        }
        books.getValue(first).post(id, rosterText("Test"), now, deadline)
        deliver()
        val writer = books.getValue(second)
        val key = writer.groups(now).single().messages.single().reference()
        writer.post(id, rosterText("Reply $first", key), now + 1, deadline + 1)
        deliver()
        writer.post(id, rosterReaction(key, "❤️"), now + 2, deadline)
        deliver()
        for (book in books.values) {
            val view = rosterTimeline(book.groups(now + 3).single().messages, server, now + 3)
            assertEquals(2, view.rows.size)
            assertEquals(key, view.quotes.values.single().reference())
            assertEquals(mapOf(second to "❤️"), view.reactions[key])
        }
        writer.post(id, rosterReaction(key, ""), now + 4, deadline)
        deliver()
        for (book in books.values) {
            assertTrue(rosterTimeline(book.groups(now + 5).single().messages, server, now + 5).reactions.isEmpty())
            val kept = rosterTimeline(book.groups(deadline).single().messages, server, deadline)
            assertEquals(1, kept.rows.size)
            assertTrue(kept.quotes.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) {
            writer.post(id, rosterText("Stale", key), deadline, deadline + 1000)
        }
    }

    @Test fun customTimerAcceptsWholeUnitsWithinTheRetentionLimit() {
        assertNull(rosterDuration("-1", RosterTimeUnit.Seconds))
        assertNull(rosterDuration("0", RosterTimeUnit.Minutes))
        assertNull(rosterDuration("4", RosterTimeUnit.Seconds))
        assertNull(rosterDuration("1.5", RosterTimeUnit.Minutes))
        assertNull(rosterDuration("9223372036854775807", RosterTimeUnit.Days))
        assertNull(rosterDuration("29", RosterTimeUnit.Days))
        assertNull(rosterDuration("2419201", RosterTimeUnit.Seconds))
        assertEquals(5_000L, rosterDuration("5", RosterTimeUnit.Seconds))
        assertEquals(900_000L, rosterDuration("15", RosterTimeUnit.Minutes))
        assertEquals(PRIVATE_GROUP_LIFETIME, rosterDuration("28", RosterTimeUnit.Days))
        assertEquals("1 hour", rosterTimeLabel(3_600_000L))
        assertEquals("28 days", rosterTimeLabel(PRIVATE_GROUP_LIFETIME))
    }

    @Test fun mentionSuggestionsAndNoticeUseExactIdentitiesOnly() {
        assertEquals(listOf(first, second), rosterMentions("Ask @", group.members, host))
        assertEquals(listOf(second), rosterMentions("Ask\n@Se", group.members, host))
        assertTrue(rosterMentions("mail@first", group.members, host).isEmpty())
        assertTrue(rosterMentions("Ask @first:", group.members, host).isEmpty())
        assertTrue(rosterMentions("Ask @creator", group.members, host).isEmpty())
        assertTrue(hasGroupMention("Thank you $first!", first))
        assertFalse(hasGroupMention("Thank you ${first}.invalid", first))
    }

    @Test fun privateLinksUseARequestOnlyQrAndRequireReapprovalOfEveryNewContact() {
        val dir = Files.createTempDirectory("private-requests").toFile()
        try {
            val links = GroupLinkStore(dir)
            val actor = "@guest:example.test"
            val scope = group.linkScope()
            val binding = group.linkBinding(host)
            val token = links.issue(scope, binding, now, once = true, duration = GroupLinkDuration.Hour)
            val active = checkNotNull(links.active(scope, now))
            val url = GroupLink(host, token).url()
            val status = GroupLinkStatus(url, active.expires, once = true)
            assertFalse(url.contains(group.id))
            assertFalse(url.contains(group.title))
            assertFalse(url.contains(first))
            assertEquals(url, readConversationInvitation(url))
            assertNull(readContactInvitation(url))
            assertNull(readConversationInvitation(GroupLink(host, token, now + 10_000L).url()))
            assertNull(readConversationInvitation(url + "?tracking"))
            assertNull(readConversationInvitation(url.replace("www.vellivex.com", "wrong.test")))
            assertTrue(status.canShowPrivateLink(group, host, now))
            assertFalse(status.canShowPrivateLink(group, first, now))
            assertFalse(status.canShowPrivateLink(group, host, active.expires))
            val request = checkNotNull(readInvitationRequest(checkNotNull(parseGroupLink(url)).request()))
            assertTrue(group.canReview(host, actor, request, active, now))
            assertFalse(group.canReview(host, first, request, active, now))
            assertFalse(group.canReview(first, actor, request, active, now))
            assertFalse(group.canReview(host, actor, request.copy(callExpires = active.expires), active, now))
            assertFalse(group.canReview(host, actor, request, active, active.expires))
            assertFalse(group.copy(id = "other").canReview(host, actor, request, active, now))
            assertFalse(group.copy(pending = listOf(actor)).canReview(host, actor, request, active, now))
            assertFalse(group.copy(paused = true).canReview(host, actor, request, active, now))
            assertFalse(group.copy(status = PrivateRosterStatus.Invited).canReview(host, actor, request, active, now))
            assertFalse(group.copy(pending = List(97) { "@guest$it:example.test" }).canReview(host, actor, request, active, now))
            assertTrue(links.claim(scope, active, binding, now))
            assertFalse(links.claim(scope, active, binding, now))
            links.issue(scope, binding, now)
            links.revoke(scope)
            assertNull(links.active(scope, now))
        } finally { dir.deleteRecursively() }
    }
}
