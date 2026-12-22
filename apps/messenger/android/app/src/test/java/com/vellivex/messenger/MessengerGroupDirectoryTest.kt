package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerGroupDirectoryTest {
    private val creator = "@owner:example.test"
    private val admin = "@admin:example.test"
    private val pending = "@pending:example.test"
    private val members = listOf(
        MessengerGroupMember(creator, MessengerMembership.Joined, true),
        MessengerGroupMember(admin, MessengerMembership.Joined, true),
    ) + (1..97).map { MessengerGroupMember("@other$it:example.test", MessengerMembership.Joined, true, label = "Seat $it") } +
        MessengerGroupMember(pending, MessengerMembership.Invited, false)
    private val roles = GroupPermissions(JSONObject().put("invite", 100).put("kick", 50).put("state_default", 100)
        .put("users", JSONObject().put(admin, 50)), setOf(creator))
    private val details = GroupDetails("!group:example.test", creator, roles, "revision", "", members)

    @Test fun searchUsesEveryCurrentIdAndLabelWithoutAssumingUnconfirmedRoles() {
        assertEquals(100, filteredGroupMembers(members, GroupRosterFilter.All, "").size)
        assertEquals(99, filteredGroupMembers(members, GroupRosterFilter.Joined, "").size)
        assertEquals("Seat 97", filteredGroupMembers(members, GroupRosterFilter.All, "   seAT 97 ").single().label)
        assertEquals(pending, filteredGroupMembers(members, GroupRosterFilter.Invited, "@PENDING:").single().userId)
        assertEquals(pending, filteredGroupMembers(members, GroupRosterFilter.Unverified, "").single().userId)
        assertTrue(filteredGroupMembers(members.dropLast(1), GroupRosterFilter.Invited, "").isEmpty())
        assertTrue(filteredGroupMembers(members, GroupRosterFilter.Admins, "").isEmpty())
        assertEquals(listOf(creator, admin), filteredGroupMembers(members, GroupRosterFilter.Admins, "", roles).map { it.userId })
    }

    @Test fun filtersCannotRelaxPromotionRemovalOrPausedGroupChecks() {
        val candidate = filteredGroupMembers(members, GroupRosterFilter.Joined, "Seat 97").single().userId
        fun actions(target: String, paused: Boolean = false, group: GroupDetails = details) =
            group.managementActions(target, paused).map { it.action }
        assertTrue(actions(creator).isEmpty())
        assertTrue(actions("@notinthisgroup:example.test").isEmpty())
        assertEquals(listOf(GroupEdit.Remove), actions(pending))
        assertEquals(listOf(GroupEdit.Demote), actions(admin, paused = true))
        assertEquals(listOf(GroupEdit.Remove), actions(candidate)) // The unverified invite is outside the search results.
        val verified = details.copy(members = members.dropLast(1))
        assertEquals(listOf(GroupEdit.Promote, GroupEdit.Remove), actions(candidate, group = verified))
        assertEquals(listOf(GroupEdit.Remove), actions(candidate, true, verified))
        assertTrue(actions(candidate, group = details.copy(actor = candidate)).isEmpty())
    }

    @Test fun scannerFailureAndPreviouslySavedComparisonsNeverOfferASaveAction() {
        val room = MessengerRoom("!direct:example.test", "Contact", admin, MessengerMembership.Joined, true, true)
        for (comparison in ContactComparison.entries) {
            val target = room.copy(contactComparison = comparison)
            assertEquals(comparison != ContactComparison.Same, target.canSaveComparison(null))
            assertEquals(comparison != ContactComparison.Same, target.canSaveComparison(ContactCodeResult.Match))
            for (bad in listOf(ContactCodeResult.Mismatch, ContactCodeResult.Own, ContactCodeResult.Invalid, ContactCodeResult.Stale))
                assertFalse(target.canSaveComparison(bad))
        }
    }
}
