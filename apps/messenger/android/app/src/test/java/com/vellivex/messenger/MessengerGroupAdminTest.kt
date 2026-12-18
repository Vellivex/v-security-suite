package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MessengerGroupAdminTest {
    private val owner = "@owner:chat.test"
    private val pat = "@pat:chat.test"
    private val lee = "@lee:chat.test"
    private val binding = groupLinkBinding("!group:chat.test", owner, "power-one", "owner-first")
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
        assertEquals("Promotions preserve invitation policy", 100, elevated.getInt("invite"))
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
        assertEquals("Team secretary", groupLabelFromDisplay("Vellivex label · Team secretary"))
        val restricted = role(role().updated(owner, GroupChange(GroupEdit.AdminPosting), users))
        assertFalse(restricted.allows(lee, change, users))
        assertTrue(restricted.allows(lee, change.copy(text = ""), users))
        assertFalse(role().allows(lee, change, users.takeLast(1)))
        assertFalse(role().allows(lee, change, users.map { if (it.userId == pat) it.copy(verified = false) else it }))
        assertNull(groupLabelFromDisplay("An ordinary Matrix display name"))
        listOf("@other:test", "Admin", "verified", "Line\nBreak", "x".repeat(33), "hidden\u202e").forEach {
            assertFalse(safeGroupLabel(it))
        }
    }

    @Test fun creatorsCanDelegateInvitationApprovalsWithoutChangingConferenceOrPostingRules() {
        val enable = GroupChange(GroupEdit.AdminInvites)
        val disable = GroupChange(GroupEdit.CreatorInvites)
        assertFalse(role().allows(owner, disable, users))
        assertFalse(role().allows(owner, enable, users.map { if (it.userId == pat) it.copy(verified = false) else it }))
        val permitted = role().updated(owner, enable, users)
        assertEquals(50, permitted.getInt("invite"))
        val promoted = role(permitted).updated(owner, GroupChange(GroupEdit.Promote, pat), users)
        assertEquals(50, promoted.getInt("invite"))
        assertFalse(role(promoted).allows(pat, disable, users))
        val locked = role(promoted).updated(owner, disable, users)
        assertTrue(role(locked).isAdmin(pat))
        assertFalse(role(locked).adminInvites)
        assertEquals(100, locked.getInt("invite"))
        assertEquals(0, locked.getJSONObject("events").getInt("org.matrix.msc3401.call.member"))
        assertTrue(role(locked).mayPost(lee))
        assertFalse(role(JSONObject(power.toString()).put("invite", 77)).allows(owner, enable, users))
    }

    @Test fun groupLabelsAreBoundToRoomSenderAndOpaquePointer() {
        val room = "!private:chat.test"
        val id = "\$one_2-S"
        val pointer = groupLabelPointer(id)
        assertEquals(id, groupLabelReference(pointer))
        assertNull(groupLabelFromDisplay(pointer))
        assertFalse(pointer.contains("Host"))
        assertNull(groupLabelReference(pointer + "/Host"))
        assertNull(groupLabelReference("Vellivex label · Host"))
        assertNull(groupLabelReference(null))
        val key = GroupLabelKey(room, pat, id)
        val content = groupLabelContent(room, pat, "Host")
        assertEquals("Host", key.read(content))
        assertNull(key.copy(owner = lee).read(content))
        assertNull(key.copy(room = "!other:chat.test").read(content))
        for (extra in listOf("m.new_content", "m.relates_to", "com.vellivex.forwarded", GROUP_PROFILE_FIELD)) {
            assertNull(key.read(JSONObject(content.toString()).put(extra, JSONObject())))
        }
        for (bad in listOf("", "admin", "@forged", "bad\uD800", "X".repeat(33))) {
            content.getJSONObject(GROUP_LABEL_FIELD).put("label", bad)
            assertNull(key.read(content))
        }
    }

    @Test fun groupLabelCacheNeverReusesAnOldReferenceOrAnotherMembersLabel() {
        val labels = GroupLabelCache()
        val key = GroupLabelKey("!group:chat.test", lee, "\$source")
        val other = key.copy(owner = owner)
        assertTrue(labels.begin(key, 1))
        assertFalse(labels.begin(other, 1))
        labels.finish()
        assertFalse(labels.begin(key, 2))
        assertTrue(labels.begin(key, 61_000))
        labels.remember(key, "Producer")
        labels.finish()
        assertNull(labels.known(other))
        assertEquals("Producer", labels.known(key))
        val newer = key.copy(event = "\$new")
        assertNull(labels.known(newer))
        labels.remember(newer, "Director")
        assertNull(labels.known(key))
        labels.forget(key.room)
        assertNull(labels.known(newer))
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
        assertNull(readGroupRequest(link.request().put("formatted_body", "Injected")))
        assertNull(readGroupRequest(link.request().put(GROUP_LABEL_FIELD, JSONObject())))
        assertNull(readGroupRequest(link.request().put(GROUP_REQUEST_FIELD, "x".repeat(33))))
    }

    @Test fun linkRotationRevocationExpiryAndRepeatDecisions() {
        val root = Files.createTempDirectory("group-link").toFile()
        val group = "!group:test"
        try {
            val store = GroupLinkStore(root)
            val first = store.issue(group, binding, 2000)
            assertEquals(first, store.current(group, 2100))
            assertNull(store.current(group, 2000L + 7 * 24 * 60 * 60 * 1000))
            assertNull(store.current("!other:test", 2200))
            val second = store.issue(group, binding, 3000)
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

    @Test fun approvalsRespectRotationExpiryAndSingleUseAcrossRestart() {
        val root = Files.createTempDirectory("group-links").toFile()
        try {
            val group = "!private:chat.test"
            val store = GroupLinkStore(root)
            store.issue(group, binding, 2000, once = true)
            val first = checkNotNull(store.active(group, 2100))
            assertTrue(first.once)
            assertFalse(first.toString().contains(first.code))
            assertFalse(store.claim("!other:chat.test", first, binding, 2200))
            assertFalse(store.claim(group, first, binding, first.expires))
            assertFalse(store.claim(group, first.copy(once = false), binding, 2200))
            assertTrue(store.decide("declined"))
            assertEquals(first, GroupLinkStore(root).active(group, 2300))
            assertTrue(store.claim(group, first, binding, 2400))
            assertFalse(GroupLinkStore(root).claim(group, first, binding, 2500))
            store.issue(group, binding, 3000)
            val reusable = checkNotNull(store.active(group, 3100))
            assertFalse(reusable.once)
            assertTrue(store.claim(group, reusable, binding, 3200))
            assertTrue(store.claim(group, reusable, binding, 3300))
            store.issue(group, binding, 4000, once = true)
            assertFalse(store.claim(group, reusable, binding, 4100))
            val latest = checkNotNull(store.active(group, 4200))
            store.revoke(group)
            assertFalse(store.claim(group, latest, binding, 4300))
        } finally { root.deleteRecursively() }
    }

    @Test fun aNewPermissionOrMembershipEventRequiresANewLinkEvenIfTheRoleIsRestored() {
        val root = Files.createTempDirectory("link-policy").toFile()
        val group = "!group:chat.test"
        try {
            val store = GroupLinkStore(root)
            for (duration in GroupLinkDuration.entries) {
                store.issue(group, binding, 1200, once = true, duration = duration)
                val link = checkNotNull(store.active(group, 1200))
                assertEquals(1200 + duration.millis, link.expires)
                assertNull(store.active(group, 1199))
                assertNull(store.active(group, link.expires))
                for (changed in listOf(
                    groupLinkBinding(group, owner, "restored-power", "owner-first"),
                    groupLinkBinding(group, owner, "power-one", "owner-rejoin"),
                    groupLinkBinding(group, pat, "power-one", "owner-first"),
                    groupLinkBinding("!other:chat.test", owner, "power-one", "owner-first"),
                )) assertFalse(GroupLinkStore(root).claim(group, link, changed, 1250))
                val saved = root.listFiles()!!.single().readText()
                for (privateText in listOf(group, owner, "power-one", "owner-first"))
                    assertFalse(saved.contains(privateText))
                assertTrue(GroupLinkStore(root).claim(group, link, binding, link.expires - 1))
            }
            val old = store.issue(group, binding, 1200)
            val file = root.listFiles()!!.single()
            for (record in listOf("90000 $old", "90000 $old once", "1200 $old once $binding Forever",
                "1200 $old reuse $binding Hour extra", "1200 $old invalid $binding Hour")) {
                file.writeText(record)
                assertNull(store.active(group, 1220))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun groupLabelsHelpFindPeopleWithoutReplacingTheirVerifiedIds() {
        val roster = users.map { it.copy(label = "Stewards") } +
            (1..12).map { MessengerGroupMember("@helper$it:chat.test", MessengerMembership.Joined, true, label = "Stewards") } +
            MessengerGroupMember("@notjoined:chat.test", MessengerMembership.Invited, true, label = "Stewards") +
            MessengerGroupMember("@nobody:chat.test", MessengerMembership.Joined, false, label = "Stewards")
        val room = MessengerRoom("!g:test", "Private", null, MessengerMembership.Joined, true, true, true, roster)
        val matches = mentionSuggestions("Hi @stE", room, owner)
        assertEquals(14, matches.size)
        assertTrue(pat in matches && lee in matches && owner !in matches)
        assertTrue(mentionSuggestions("@ste", room, null).isEmpty())
        assertTrue(mentionSuggestions("@ste", room.copy(peerVerified = false), owner).isEmpty())
        assertFalse(JSONObject().addGroupMentions(room, "@Stewards").has("m.mentions"))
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
