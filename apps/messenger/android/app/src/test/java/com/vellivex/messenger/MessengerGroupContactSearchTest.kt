package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerGroupContactSearchTest {
    private val contact = MessengerRoom("!direct:fixture", "Garden Club", "@river:fixture",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)

    @Test fun searchesDisplayNameAndAccountWithoutExactCaseOrOuterWhitespace() {
        assertTrue(groupContactMatches(contact, "  gArDeN  "))
        assertTrue(groupContactMatches(contact, "@RiVer"))
        assertTrue(groupContactMatches(contact, "   "))
        assertFalse(groupContactMatches(contact, "other member"))
        assertFalse(groupContactMatches(contact, "!direct"))
    }

    @Test fun invitationSelectionTracksTheDisplayedPersonConversationAndKeyButIgnoresUnreadCounts() {
        val owner = "@me:fixture"
        val original = contact.copy(contactKeyRevision = ContactKeyRevision("one"))
        fun choices(vararg rooms: MessengerRoom) = groupInviteContacts(MessengerState(userId = owner, rooms = rooms.toList()))
        val choice = choices(original).single()
        assertEquals("GroupInviteContact", choice.toString())
        assertEquals(choice, choices(original.copy(unread = true, pinned = true, contactKeyRevision = ContactKeyRevision("one"))).single())
        for (changed in listOf(original.copy(title = "Changed"), original.copy(id = "!replacement:fixture"),
            original.copy(peerId = "@other:fixture"), original.copy(contactKeyRevision = ContactKeyRevision("two")),
            original.copy(contactKeyRevision = null))) {
            assertFalse(choice in choices(changed))
        }
        val sameName = original.copy(id = "!other:fixture", peerId = "@other:fixture")
        assertEquals(listOf("@other:fixture", "@river:fixture"),
            choices(original, original.copy(id = "!duplicate:fixture"), sameName).map { it.id })
        assertTrue(groupInviteContacts(MessengerState(rooms = listOf(original))).isEmpty())
        assertTrue(choices(original.copy(peerId = owner), original.copy(peerId = null),
            original.copy(peerVerified = false), original.copy(encrypted = false), original.copy(isGroup = true),
            original.copy(selfNotes = true), original.copy(membership = MessengerMembership.Invited),
            original.copy(contactKeyChanged = true), original.copy(contactComparison = ContactComparison.Disagreement),
            original.copy(contactComparison = ContactComparison.Unavailable), original.copy(contactComparison = ContactComparison.Changed)).isEmpty())
    }

    @Test fun sharingRequiresAnUnexpiredGroupLinkForTheSignedInAdminAndOpenGroup() {
        val owner = "@me:fixture"
        val room = contact.copy(id = "!group:fixture", peerId = null, isGroup = true, canInvite = true)
        val state = MessengerState(userId = owner, selectedRoomId = room.id, rooms = listOf(room), connection = MessengerConnection.Synced)
        val now = 1_800_000_000_000L
        val link = GroupLinkStatus(GroupLink(owner, "G".repeat(32)).url(), now + GroupLinkDuration.Week.millis)
        assertTrue(link.canShowGroupLink(room.id, state, now))
        assertTrue(link.copy(once = true).canShowGroupLink(room.id, state, link.expires - 1))
        assertFalse(link.canShowGroupLink(room.id, state, link.expires))
        assertFalse(link.canShowGroupLink(room.id, state, now - 1))
        assertFalse(link.canShowGroupLink("!other:fixture", state, now))
        for (changed in listOf(state.copy(userId = null), state.copy(userId = "@other:fixture"),
            state.copy(selectedRoomId = null), state.copy(connection = MessengerConnection.Offline))) {
            assertFalse(link.canShowGroupLink(room.id, changed, now))
        }
        for (changed in listOf(room.copy(canInvite = false), room.copy(isGroup = false),
            room.copy(encrypted = false), room.copy(membership = MessengerMembership.Invited))) {
            assertFalse(link.canShowGroupLink(room.id, state.copy(rooms = listOf(changed)), now))
        }
        val callUrl = GroupLink(owner, "C".repeat(32), now + CALL_REQUEST_LIFETIME).url()
        for (changed in listOf(link.copy(url = ""), link.copy(url = link.url + "?extra"),
            link.copy(url = callUrl), link.copy(companionBinding = "call"))) {
            assertFalse(changed.canShowGroupLink(room.id, state, now))
        }
    }
}
