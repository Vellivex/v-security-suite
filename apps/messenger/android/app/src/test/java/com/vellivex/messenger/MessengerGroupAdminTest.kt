package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MessengerGroupAdminTest {
    private val owner = "@owner:chat.test"
    private val pat = "@pat:chat.test"
    private val lee = "@lee:chat.test"
    private val users = listOf(owner, pat, lee).map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
    private val power = JSONObject().put("state_default", 100).put("invite", 100)
        .put("events", JSONObject().put("org.matrix.msc3401.call.member", 0))
        .put("unrelated", JSONObject().put("key", 1))
    private fun role(value: JSONObject = power) = GroupPermissions(value, setOf(owner))

    @Test fun promotionsKeepConferencePermissionsAndProtectTheCreator() {
        val give = GroupChange(GroupEdit.Promote, pat)
        assertFalse(role().allows(lee, give, users))
        assertFalse(role().allows(owner, give, users.map { if (it.userId == pat) it.copy(verified = false) else it }))
        assertFalse(role().allows(owner, give, users.map { if (it.userId == pat) it.copy(membership = MessengerMembership.Invited) else it }))
        val elevated = role().updated(owner, give, users)
        assertEquals(100, power.getInt("invite"))
        assertEquals(50, elevated.getInt("invite"))
        assertFalse(elevated.getJSONObject("users").has(owner))
        assertEquals(0, elevated.getJSONObject("events").getInt("org.matrix.msc3401.call.member"))
        assertEquals(1, elevated.getJSONObject("unrelated").getInt("key"))
        assertTrue(role(elevated).allows(pat, GroupChange(GroupEdit.Remove, lee), users))
        assertFalse(role(elevated).allows(pat, GroupChange(GroupEdit.Remove, owner), users))
        assertFalse(role(elevated).allows(pat, GroupChange(GroupEdit.Promote, lee), users))
        assertFalse(role(elevated).allows(owner, GroupChange(GroupEdit.Remove, pat), users))
        val demoted = role(elevated).updated(owner, GroupChange(GroupEdit.Demote, pat), users)
        assertFalse(role(demoted).isAdmin(pat))
        assertFalse(role(demoted).allows(pat, GroupChange(GroupEdit.Remove, lee), users))
    }

    @Test fun invitationsCanBeWithdrawnButUnknownPeopleAndStaleOwnersAreRejected() {
        val waiting = users.map { if (it.userId == lee) it.copy(verified = false, membership = MessengerMembership.Invited) else it }
        val remove = GroupChange(GroupEdit.Remove, lee)
        assertTrue(role().allows(owner, remove, waiting))
        assertFalse(role().allows(owner, remove, waiting.dropLast(1)))
        assertFalse(role().allows(owner, remove, waiting.drop(1)))
        assertFalse(role().allows(owner, GroupChange(GroupEdit.Remove, owner), waiting))
    }

    @Test fun adminPostingIsEnforcedAtTheEncryptedEventAndComposerBoundaries() {
        val restricted = role().updated(owner, GroupChange(GroupEdit.AdminPosting), users)
        assertEquals(50, restricted.getJSONObject("events").getInt("m.room.encrypted"))
        assertTrue(role(restricted).mayPost(owner))
        assertFalse(role(restricted).mayPost(pat))
        assertFalse(role(restricted).allows(pat, GroupChange(GroupEdit.EveryonePosting), users))
        assertTrue(role(role(restricted).updated(owner, GroupChange(GroupEdit.EveryonePosting), users)).mayPost(lee))
        val room = MessengerRoom("!g:test", "Private", null, MessengerMembership.Joined, true, true, true, users, canPost = false)
        val screen = MessengerState(userId = pat, connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready,
            rooms = listOf(room), selectedRoomId = room.id)
        assertFalse(screen.canSend)
        assertTrue(screen.copy(rooms = listOf(room.copy(canPost = true))).canSend)
    }

    @Test fun labelsAreOwnOnlyAndNeverGrantAGroupRole() {
        val change = GroupChange(GroupEdit.Label, lee, "Team secretary")
        assertTrue(role().allows(lee, change, users))
        assertFalse(role().allows(owner, change, users))
        assertFalse(role().isAdmin(lee))
        assertNull(groupLabelDisplay(""))
        assertEquals("Team secretary", groupLabelFromDisplay(groupLabelDisplay(change.text)))
        assertNull(groupLabelFromDisplay("An ordinary Matrix display name"))
        listOf("@other:test", "Admin", "verified", "Line\nBreak", "x".repeat(33), "hidden\u202e").forEach {
            assertFalse(safeGroupLabel(it))
        }
    }

    @Test fun groupLinkIsOpaqueCanonicalAndCarriesNoRoomInformation() {
        val link = GroupLink(owner, "x".repeat(32))
        assertEquals(owner, parseGroupLink(link.url())?.owner)
        assertEquals(link.code, parseGroupLink(link.url())?.code)
        assertNull(matrixUserId(link.url()))
        assertFalse(link.url().contains(owner))
        assertFalse(link.url().contains("!g:chat.test"))
        assertNull(parseGroupLink(link.url().replace("www.vellivex.com", "www.vellivex.com.example")))
        assertNull(parseGroupLink(link.url().replace("https:", "http:")))
        assertNull(parseGroupLink(link.url() + "?via=another"))
        assertNull(parseGroupLink(link.url().dropLast(1)))
        assertEquals(link.code, readGroupRequest(link.request()))
        assertNull(readGroupRequest(link.request().put("com.vellivex.forwarded", true)))
        assertNull(readGroupRequest(link.request().put("m.relates_to", JSONObject())))
        assertNull(readGroupRequest(link.request().put("m.new_content", JSONObject())))
        assertNull(readGroupRequest(link.request().put(GROUP_REQUEST_FIELD, "x".repeat(33))))
    }

    @Test fun linkRotationRevocationExpiryAndRepeatDecisions() {
        val root = Files.createTempDirectory("group-link").toFile()
        val group = "!group:test"
        try {
            val store = GroupLinkStore(root)
            val first = store.issue(group, 2000)
            assertEquals(first, store.current(group, 2100))
            assertNull(store.current(group, 2000L + 7 * 24 * 60 * 60 * 1000))
            assertNull(store.current("!other:test", 2200))
            val second = store.issue(group, 3000)
            assertNotEquals(first, second)
            assertEquals(second, store.current(group, 3100))
            assertFalse(store.decided("request"))
            assertTrue(store.decide("request"))
            assertTrue(store.decided("request"))
            assertFalse(store.decide("request"))
            store.revoke(group)
            assertNull(store.current(group, 3200))
            assertTrue(root.listFiles().orEmpty().none { it.name.contains(group) || it.name.contains("request") })
        } finally { root.deleteRecursively() }
    }

    @Test fun mentionsMatchFullVerifiedIdsAndDoNotDrawFromInvitations() {
        val room = MessengerRoom("!g:test", "Private", null, MessengerMembership.Joined, true, true, true, users)
        assertEquals(listOf(pat), mentionSuggestions("Hi @p", room, owner))
        assertTrue(mentionSuggestions("email@p", room, owner).isEmpty())
        assertTrue(mentionSuggestions("@p", room.copy(peerVerified = false), owner).isEmpty())
        assertTrue(hasGroupMention("$pat, hello", pat))
        assertFalse(hasGroupMention("person$pat", pat))
        assertFalse(hasGroupMention("$pat.example", pat))
        val ids = JSONObject().addGroupMentions(room, "$pat, $pat @outsider:chat.test").getJSONObject("m.mentions").getJSONArray("user_ids")
        assertEquals(1, ids.length())
        assertEquals(pat, ids.getString(0))
        assertFalse(safeGroupDescription("unsafe\u202e"))
        assertFalse(safeGroupDescription("x".repeat(241)))
        assertTrue(safeGroupDescription("Weekly fixtures"))
    }
}
