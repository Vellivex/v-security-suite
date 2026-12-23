package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerGroupPrivacyTest {
    private val owner = "@owner:example.test"
    private val contact = "@friend:example.test"
    private val dm = MessengerRoom("!dm:example.test", "Friend", contact, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("original"))
    private val joins = mapOf(owner to "\$ownerJoin", contact to "\$memberJoin")
    private val legacy = GroupProfileSource("!group:example.test", owner, owner, joins,
        "Old name", "Old description", true)

    @Test fun queuedInvitationsRemainBoundToTheReviewedAccountChatDisplayAndKey() {
        val selected = checkNotNull(dm.groupInviteContact(owner))
        assertTrue(selected.matches(owner, dm.copy(unread = true, pinned = true)))
        assertFalse(selected.matches("@other:example.test", dm))
        assertNull(dm.copy(contactKeyRevision = null).groupInviteContact(owner))
        for (changed in listOf(dm.copy(peerId = owner), dm.copy(peerId = "@other:example.test"),
            dm.copy(title = "Updated"), dm.copy(id = "!new:example.test"), dm.copy(contactKeyRevision = null),
            dm.copy(contactKeyRevision = ContactKeyRevision("replacement")), dm.copy(encrypted = false),
            dm.copy(peerVerified = false), dm.copy(contactComparison = ContactComparison.Changed),
            dm.copy(membership = MessengerMembership.Invited), dm.copy(contactKeyChanged = true),
            dm.copy(contactComparison = ContactComparison.Unavailable), dm.copy(isGroup = true))) {
            assertFalse(selected.matches(owner, changed))
        }
    }

    @Test fun anOldTitleIsOnlyAnEditableSuggestionForTheCurrentCreator() {
        val profiles = GroupProfileSync()
        assertNull(profiles.visible(legacy, legacy.serverName))
        assertFalse(profiles.begin(legacy, null, 0))
        assertEquals(GroupProfileText("Old name", "Old description"), legacy.legacyForEditing())
        assertEquals("", legacy.copy(topic = "invalid\ntext").legacyForEditing()?.description)
        for (other in listOf(legacy.copy(self = contact), legacy.copy(canPublish = false),
            legacy.copy(joins = joins - contact), legacy.copy(joins = joins - owner),
            legacy.copy(topic = groupProfileTopic("\$encrypted")), legacy.copy(serverName = PRIVATE_GROUP_NAME),
            legacy.copy(serverName = "unsafe\nname"))) {
            assertNull(other.legacyForEditing())
        }
    }

    @Test fun onlyTheCurrentOwnerOfAnOldLabelGetsACopyForEditing() {
        val members = joins.keys.map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        val oldLabel = groupLabelFromDisplay("Vellivex label · Host")
        val settings = GroupDetails(legacy.room, owner, GroupPermissions(JSONObject(), setOf(owner)), "power",
            "", members, ownMembership = joins[owner], ownLegacyLabel = oldLabel)
        assertEquals("Host", settings.editableLabel)
        assertTrue(settings.members.all { it.label == null })
        assertNull(settings.copy(ownMembership = null).editableLabel)
        assertNull(settings.copy(ownLabelReference = "\$protected").editableLabel)
        assertNull(settings.copy(members = members.drop(1)).editableLabel)
        assertNull(settings.copy(members = members.map { it.copy(verified = false) }).editableLabel)
        val current = settings.copy(ownLabelReference = "\$protected",
            members = listOf(members.first().copy(label = "Current"), members.last()))
        assertEquals("Current", current.editableLabel)
    }
}
