package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerInboxSelectionPolicyTest {
    private val a = MessengerRoom("!a:t", "A", "@a:t", MessengerMembership.Joined, true, true, pinned = true)
    private val b = a.copy(id = "!b:t", title = "B", peerId = "@b:t", pinned = false, unread = true)
    private val pending = a.copy(id = "!i:t", membership = MessengerMembership.Invited)
    private val archived = a.copy(id = "!old:t", archived = true)
    private val rows = listOf(a, b, pending, archived)
    private val state = MessengerState(userId = "@me:t", connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = rows)

    @Test fun originalBlueIsSharedByChatAndCallControls() {
        assertEquals(androidx.compose.ui.graphics.Color(0xFFA5E5ED), VxBlue)
        assertEquals(VxBlue, CallColors.blue)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF0C151B), VxInk)
        assertEquals(VxInk, palettes.first().backdrop)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF254B55), palettes.first().bubble)
    }

    @Test fun scopesToJoinedVisibleChats() {
        fun shown(view: InboxView, query: String = "") =
            visibleInboxRooms(rows, view, setOf(a.id), query).selectableIds()
        assertEquals(setOf(a.id, b.id), shown(InboxView.All))
        assertEquals(setOf(a.id), shown(InboxView.Custom))
        assertEquals(setOf(b.id), shown(InboxView.Unread))
        assertEquals(setOf(b.id), shown(InboxView.All, "B"))
        assertEquals(setOf(archived.id), shown(InboxView.Archive))
        assertTrue(shown(InboxView.Requests).isEmpty())
    }

    @Test fun rejectsAccountAndMembershipChanges() {
        assertTrue(state.canManageChats("@me:t"))
        assertFalse(state.canManageChats("@a:t"))
        assertFalse(state.copy(selectedRoomId = a.id).canManageChats("@me:t"))
        assertFalse(state.copy(connection = MessengerConnection.SignedOut).canManageChats("@me:t"))
        assertFalse(state.copy(recovery = MessengerRecovery.Checking).canManageChats("@me:t"))
        val request = InboxBatch(InboxAction.Archive, setOf(a.id, b.id))
        assertTrue(request.availableIn(rows))
        assertFalse(request.availableIn(listOf(a)))
        assertFalse(request.availableIn(listOf(a, b.copy(membership = MessengerMembership.Invited))))
        assertFalse(request.copy(ids = emptySet()).availableIn(rows))
        assertFalse(request.copy(ids = setOf(pending.id)).availableIn(rows))
        assertFalse(request.toString().contains(a.id))
    }

    @Test fun noOpAndMixedState() {
        assertFalse(InboxAction.Archive.needed(archived))
        assertFalse(InboxAction.Restore.needed(a))
        assertFalse(InboxAction.Read.needed(a))
        assertFalse(InboxAction.Unread.needed(b))
        assertTrue(InboxAction.Archive.needed(a))
        assertTrue(InboxAction.Restore.needed(archived))
        assertTrue(InboxAction.Read.needed(b))
        assertTrue(InboxAction.Unread.needed(a))
    }
}
