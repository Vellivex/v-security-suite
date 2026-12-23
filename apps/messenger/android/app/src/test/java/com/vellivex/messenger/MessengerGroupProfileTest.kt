package com.vellivex.messenger

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.RoomStateEvent
import uniffi.ruma_events.StateEventType

class MessengerGroupProfileTest {
    private val owner = "@owner:example.test"
    private val member = "@member:example.test"
    private val third = "@other:example.test"
    private val room = "!one:example.test"
    private val joined = mapOf(owner to "\$creator_join", member to "\$first_join")
    private val profileId = "\$opaque_original_event"
    private val source = GroupProfileSource(room, owner, member, joined, PRIVATE_GROUP_NAME, groupProfileTopic(profileId), true)
    private val content = GroupProfileText("Family plans", "Bring a picnic")
    private val profile = GroupProfile(content, joined.values.toSet())
    private fun packet() = profile.encryptedContent(room)

    @Test fun onlyTheGenericNameAndOpaqueReferenceBelongInRoomState() {
        assertEquals(profileId, groupProfileReference(source.topic))
        for (value in listOf(content.name, content.description, room, member, owner)) {
            assertFalse(source.topic.contains(value))
            assertFalse(PRIVATE_GROUP_NAME.contains(value))
        }
        assertNull(groupProfileReference(source.topic + "/room"))
        assertNull(groupProfileReference(source.topic + "?redirect=one"))
        assertNull(groupProfileReference(content.description))
        assertEquals("m.notice", packet().getString("msgtype"))
        assertFalse(packet().getString("body").contains(content.name))
        assertFalse(packet().has("m.relates_to"))
        assertEquals(profile, authenticatedGroupProfile(source, profileId, owner, packet()))
    }

    @Test fun rejectOtherSendersOtherRoomsReplayedEditsAndMalformedPayloads() {
        assertNull(authenticatedGroupProfile(source, profileId, member, packet()))
        assertNull(authenticatedGroupProfile(source, "\$old", owner, packet()))
        assertNull(authenticatedGroupProfile(source.copy(room = "!other:test"), profileId, owner, packet()))
        assertNull(authenticatedGroupProfile(source.copy(joins = joined - owner), profileId, owner, packet()))
        assertNull(authenticatedGroupProfile(source.copy(joins = joined - member), profileId, owner, packet()))
        assertNull(authenticatedGroupProfile(source, profileId, owner, packet().put("msgtype", "m.text")))
        for (key in listOf("m.relates_to", "m.new_content", "com.vellivex.forwarded", "com.vellivex.timed_text"))
            assertNull(authenticatedGroupProfile(source, profileId, owner, packet().put(key, true)))
        for (name in listOf("", " x ", "a\nb", SELF_ROOM_TITLE, PRIVATE_GROUP_NAME, "q".repeat(61), "fake\u202e")) {
            val malformed = packet().apply { getJSONObject(GROUP_PROFILE_FIELD).put("name", name) }
            assertNull(authenticatedGroupProfile(source, profileId, owner, malformed))
        }
        for (bad in listOf("a\nb", "a".repeat(241), 94)) {
            val malformed = packet().apply { getJSONObject(GROUP_PROFILE_FIELD).put("description", bad) }
            assertNull(authenticatedGroupProfile(source, profileId, owner, malformed))
        }
        val duplicate = packet().apply {
            getJSONObject(GROUP_PROFILE_FIELD).put("joins", JSONArray(listOf("\$join", "\$join")))
        }
        assertNull(authenticatedGroupProfile(source, profileId, owner, duplicate))
    }

    @Test fun aReturningMemberNeedsFreshCiphertextWhileUninterruptedMembersKeepTheTitle() {
        val ownerState = source.copy(self = owner)
        val joinedAgain = joined + (member to "\$different_join")
        assertTrue(source.canRead(profile))
        assertFalse(source.copy(joins = joinedAgain).canRead(profile))
        assertTrue(ownerState.copy(joins = joinedAgain).canRead(profile))
        assertTrue(ownerState.copy(joins = joinedAgain).needsReissue(profile))
        assertFalse(source.copy(joins = joinedAgain).needsReissue(profile))
        assertFalse(ownerState.copy(joins = joinedAgain, canPublish = false).needsReissue(profile))
        assertFalse(ownerState.copy(joins = joined - member).needsReissue(profile))
        val expanded = joined + (third to "\$late_join")
        assertTrue(ownerState.copy(joins = expanded).needsReissue(profile))
        val fresh = GroupProfile(content, expanded.values.toSet())
        assertFalse(ownerState.copy(joins = joined).needsReissue(fresh))
        assertTrue(source.copy(self = third, joins = expanded).canRead(fresh))
        assertFalse(ownerState.copy(joins = expanded).needsReissue(fresh))
    }

    @Test fun aCreatorWithANewJoinCannotRepublishAnEarlierProfileWithoutExplicitReplacement() {
        val changed = source.copy(self = owner, joins = joined + (owner to "\$new_owner_join"))
        val sync = GroupProfileSync()
        sync.remember(room, owner, profileId, profile)
        assertFalse(changed.canRead(profile))
        assertFalse(changed.needsReissue(profile))
        assertNull(sync.visible(changed, null))
        assertFalse(sync.begin(changed, null, 1))
        val roles = GroupPermissions(org.json.JSONObject(), setOf(owner))
        val members = joined.keys.map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        val missing = GroupDetails(room, owner, roles, "revision", "", members, changed)
        val rename = GroupChange(GroupEdit.Title, text = "New name")
        val replacement = rename.copy(replaceUnavailable = true)
        assertTrue(missing.unavailable)
        assertFalse(missing.permitsProfileChange(rename))
        assertTrue(missing.permitsProfileChange(replacement))
        assertFalse(missing.permitsProfileChange(replacement.copy(action = GroupEdit.Description)))
        assertFalse(missing.copy(title = "Synced").permitsProfileChange(replacement))
        assertFalse(missing.copy(actor = member, profile = source).permitsProfileChange(replacement))
        assertFalse(missing.copy(roomId = "!another:test").permitsProfileChange(replacement))
        assertFalse(missing.copy(profile = changed.copy(canPublish = false)).permitsProfileChange(replacement))
    }

    @Test fun profileChecksTheWholeActiveRosterIncludingLateJoinsAndOutstandingInvitations() {
        fun state(id: String, status: String = "join", sender: String = id) = RoomStateEvent(
            StateEventType.RoomMember, id, sender, org.json.JSONObject().put("membership", status).toString(),
            joined[id] ?: "\$new", 1uL)
        val roster = joined.keys.map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        val events = roster.map { state(it.userId) }
        assertEquals(joined, checkedGroupProfileJoins(roster, events))
        assertEquals(joined, checkedGroupProfileJoins(roster, events + state(third, "leave")))
        assertNull(checkedGroupProfileJoins(roster, events + state(third)))
        assertNull(checkedGroupProfileJoins(roster, events + state(third, "invite", owner)))
        assertNull(checkedGroupProfileJoins(roster, events + state(owner)))
        assertNull(checkedGroupProfileJoins(roster, events.take(1)))
        assertNull(checkedGroupProfileJoins(roster, events.take(1) + state(member, "join", owner)))
        val invited = roster + MessengerGroupMember(third, MessengerMembership.Invited, true)
        assertEquals(joined, checkedGroupProfileJoins(invited, events + state(third, "invite", owner)))
        assertNull(checkedGroupProfileJoins(invited, events + state(third)))
        assertNull(checkedGroupProfileJoins(invited, events))
        assertNull(checkedGroupProfileJoins(roster.map { it.copy(verified = false) }, events))
    }

    @Test fun draftIsPrivateToCreatorAndPublicationIsBoundedWithNoRetryAfterSuccess() {
        val sync = GroupProfileSync()
        val pending = source.copy(topic = "")
        val ownerState = pending.copy(self = owner)
        assertNull(sync.visible(pending, content.name))
        assertEquals(content.name, sync.visible(ownerState, content.name)?.name)
        assertFalse(sync.begin(pending, content.name, 0))
        assertFalse(sync.begin(ownerState.copy(joins = joined - member), content.name, 0))
        assertFalse(sync.begin(ownerState.copy(canPublish = false), content.name, 0))
        for (index in 0..2) {
            val now = 12_000L * index
            assertTrue(sync.begin(ownerState, content.name, now))
            assertTrue(sync.stillPending(ownerState))
            assertFalse(sync.begin(ownerState, content.name, now + 14_000))
            sync.finish()
            assertFalse(sync.begin(ownerState, content.name, now + 10))
        }
        assertFalse(sync.begin(ownerState, content.name, 90_000))
        sync.remember(room, owner, profileId, profile)
        sync.published(ownerState, 90_000)
        assertFalse(sync.stillPending(ownerState))
        assertFalse(sync.begin(ownerState, content.name, 120_000))
        assertEquals(content, sync.visible(source, null))
        assertNull(sync.visible(source.copy(topic = groupProfileTopic("\$changed")), null))
        sync.forget(room)
        assertNull(sync.visible(source, null))
    }

    @Test fun publicationNeverUsesAStaleTitleForALaterPointerOrAnOlderRoom() {
        val sync = GroupProfileSync()
        sync.remember(room, owner, profileId, profile)
        val newer = source.copy(topic = groupProfileTopic("\$later"))
        assertNull(sync.known(newer))
        assertNull(sync.known(source.copy(room = "!another:example.test")))
        assertNull(sync.known(source.copy(creator = member)))
        assertTrue(sync.begin(newer, null, 0))
        sync.finish()
        val update = profile.copy(text = GroupProfileText("Next trip", ""))
        sync.remember(room, owner, "\$later", update)
        assertEquals(update.text, sync.visible(newer, null))
        assertNull(sync.visible(source, null))
        val legacy = source.copy(serverName = "Legacy", topic = "Previous topic")
        assertTrue(legacy.legacy)
        assertFalse(sync.begin(legacy, null, 99_000))
    }

    @Test fun interruptedLegacyMigrationNeverUsesAnOldNameInsteadOfEncryptedDetails() {
        val legacyName = "Old public name"
        val interrupted = source.copy(serverName = legacyName)
        val legacy = interrupted.copy(topic = "Old public topic")
        assertTrue(interrupted.nameStillPublic)
        assertFalse(interrupted.legacy)
        assertFalse(legacy.nameStillPublic)
        assertTrue(legacy.legacy)
        assertFalse(source.nameStillPublic)
        assertNull(legacy.legacyForEditing())
        assertNull(interrupted.copy(self = owner).legacyForEditing())
        assertEquals(GroupProfileText(legacyName, legacy.topic), legacy.copy(self = owner).legacyForEditing())
        val cache = GroupProfileSync()
        assertNull(cache.visible(legacy, legacyName))
        assertNull(cache.visible(legacy.copy(self = owner), legacyName))
        assertNull(cache.visible(interrupted, legacyName))
        cache.remember(room, owner, profileId, profile)
        assertEquals(content, cache.visible(interrupted, null))
        assertEquals(content, cache.visible(source, null))
    }

    @Test fun onlyAConnectedCreatorWithCurrentVerifiedDetailsCanFinishANameMigration() {
        val members = joined.keys.map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        val roles = GroupPermissions(org.json.JSONObject(), setOf(owner))
        val interrupted = source.copy(serverName = "Old name", self = owner)
        val details = GroupDetails(room, owner, roles, "revision", content.description, members, interrupted, content.name)
        val repair = GroupChange(GroupEdit.HideOldName)
        assertTrue(details.permitsProfileChange(repair))
        assertFalse(details.permitsProfileChange(repair.copy(text = "Replacement")))
        assertFalse(details.permitsProfileChange(repair.copy(member = member)))
        assertFalse(details.permitsProfileChange(repair.copy(replaceUnavailable = true)))
        assertFalse(details.copy(title = "").permitsProfileChange(repair))
        assertFalse(details.copy(actor = member, profile = interrupted.copy(self = member)).permitsProfileChange(repair))
        assertFalse(details.copy(profile = interrupted.copy(topic = "Legacy topic")).permitsProfileChange(repair))
        assertFalse(details.copy(profile = interrupted.copy(serverName = PRIVATE_GROUP_NAME)).permitsProfileChange(repair))
        assertFalse(details.copy(profile = interrupted.copy(canPublish = false)).permitsProfileChange(repair))
        assertFalse(details.copy(profile = interrupted.copy(joins = joined - member)).permitsProfileChange(repair))
        assertFalse(details.copy(members = members.map { it.copy(verified = false) }).permitsProfileChange(repair))
        assertTrue(runCatching { roles.updated(owner, repair, members) }.isFailure)
    }

    @Test fun onlyTheOwnerOfAVerifiedGroupCanEditTheTitleOrDescription() {
        val roles = GroupPermissions(org.json.JSONObject(), setOf(owner))
        val members = joined.keys.map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        for (edit in listOf(GroupEdit.Title, GroupEdit.Description)) {
            val change = GroupChange(edit, text = "Picnic")
            assertTrue(roles.allows(owner, change, members))
            assertFalse(roles.allows(member, change, members))
            assertFalse(roles.allows(owner, change, members.map { it.copy(verified = false) }))
            assertFalse(roles.allows(owner, change.copy(text = "x\ny"), members))
        }
    }
}
