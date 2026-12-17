package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerCallLinksTest {
    private val now = 1_800_000_000_000L
    private val direct = MessengerRoom("!room:example.test", "Personal title", "@contact:example.test",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)
    private val members = listOf("one", "two", "three").map {
        MessengerGroupMember("@$it:example.test", MessengerMembership.Joined, true, "$" + it)
    }
    private val group = direct.copy(id = "!group:example.test", isGroup = true, peerId = null,
        canReadHistory = true, members = members)

    @Test fun privateLinkHasNoBearerOrContactDetailsAndOnlyWorksForTheIntendedConversation() {
        val url = MessengerCallLink.create(direct, now)
        assertNotEquals(url, MessengerCallLink.create(direct, now))
        assertFalse(url.contains(direct.id))
        assertFalse(url.contains(requireNotNull(direct.peerId)))
        assertFalse(url.contains(direct.title))
        assertNull(vellivexInvitationContact(url))
        val link = requireNotNull(MessengerCallLink.parse(url))
        assertEquals(direct, link.resolve(listOf(group, direct), now))
        assertNull(link.resolve(listOf(group), now))
        assertNull(link.resolve(listOf(direct.copy(encrypted = false)), now))
        assertNull(link.resolve(listOf(direct.copy(peerVerified = false)), now))
        assertNull(link.resolve(listOf(direct.copy(membership = MessengerMembership.Invited)), now))
        assertNull(link.resolve(listOf(direct), now + CALL_LINK_LIFETIME))
        assertNull(link.resolve(listOf(direct), now - 60_001))
        assertFalse(link.toString().contains(url.substringAfter('#')))
    }

    @Test fun modifiedOrLookalikeLinksDoNotMatch() {
        val url = MessengerCallLink.create(group, now)
        val later = url.replace((now + CALL_LINK_LIFETIME).toString(), (now + CALL_LINK_LIFETIME + 10).toString())
        assertNull(requireNotNull(MessengerCallLink.parse(later)).resolve(listOf(group), now))
        for (bad in listOf(url + "x", url + "?redirect", url.removeSuffix(url.takeLast(2)), url.replace("https:", "http:"),
            url.replace(".com/", ".com.other.test/"), url.replace("#", "?"), url.replace(".com/", ".com:443/"),
            url.replace("#", "#/"), vellivexInvitation("@a:example.test"), "x".repeat(2000))) {
            assertNull(MessengerCallLink.parse(bad))
        }
    }

    @Test fun membershipAndVerificationAreRecheckedIncludingRejoins() {
        val link = requireNotNull(MessengerCallLink.parse(MessengerCallLink.create(group, now)))
        val reordered = group.copy(members = members.reversed(), title = "Renamed")
        assertEquals(reordered, link.resolve(listOf(reordered), now))
        for (other in listOf(group.copy(canReadHistory = false), group.copy(members = members.drop(1)),
            group.copy(members = members + members.first()), group.copy(peerVerified = false),
            group.copy(members = members.dropLast(1) + members.last().copy(verified = false)),
            group.copy(members = members.dropLast(1) + members.last().copy(membershipEvent = "$" + "rejoined")),
            group.copy(members = members.dropLast(1) + members.last().copy(membership = MessengerMembership.Invited)))) {
            assertNull(link.resolve(listOf(other), now))
        }
    }

    @Test fun recentShortcutsAreOptInBoundedAndResetOnLock() {
        val recent = MessengerCallRecents()
        recent.connected("a", "r1")
        assertTrue(recent.recent("a").isEmpty())
        recent.setEnabled("a", true)
        repeat(15) { recent.connected("a", "r$it") }
        assertEquals(8, recent.recent("a").size)
        assertTrue(recent.recent("b").isEmpty())
        recent.connected("a", "r10")
        assertEquals("r10", recent.recent("a").first())
        assertEquals(8, recent.recent("a").size)
        recent.clear()
        assertTrue(recent.recent("a").isEmpty())
        assertFalse(recent.enabled("a"))
    }

    @Test fun callGesturesOnlyUseVerifiedSeatsAndExpireIndependently() {
        val events = MessengerLiveCallEvents()
        events.receive(0, "up")
        events.receive(8, "ready")
        assertTrue(events.ready.isEmpty())
        assertTrue(events.hands.isEmpty())
        events.receive(0, "ready")
        events.receive(0, "up")
        assertEquals(setOf(0), events.hands)
        val sent = mutableListOf<String>()
        events.react("arbitrary text") { sent += it }
        events.react("yes") { sent += it }
        assertEquals(listOf("yes"), sent)
        events.receive(0, "clap")
        val first = events.feedback.getValue(0).first
        events.receive(0, "laugh")
        events.clear(0, first)
        assertEquals("😂", events.feedback.getValue(0).second)
        events.receive(0, "left")
        assertTrue(events.hands.isEmpty())
        assertFalse(events.feedback.containsKey(0))
    }
}
