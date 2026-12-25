// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MessengerMaximumPolicyTest {
    private val owner = "@owner:test"
    private val direct = MessengerRoom("!one:test", "Contact", "@peer:test", MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("current"))
    private val notes = direct.copy(peerId = null, selfNotes = true, contactKeyRevision = null)
    private val group = direct.copy(isGroup = true, peerId = null)
    private val active = MaximumDelivery.VerifiedOnly
    private fun text() = JSONObject().put("msgtype", "m.text").put("body", "hello")

    @Test fun normalModeDefersToExistingChecks() {
        for (room in listOf(group, notes, direct, direct.copy(firstContact = true))) {
            assertNull(MaximumDelivery.Regular.block(owner, room, text().put("file", JSONObject())))
        }
    }

    @Test fun interruptedProtectionBlocksEvenPreviouslyVerifiedChats() {
        for (room in listOf(group, notes, direct, direct.copy(firstContact = true))) {
            for (content in listOf(null, text(), text().put(CALL_INVITE_KEY, JSONObject())))
                assertEquals(MAXIMUM_PAUSE, MaximumDelivery.Suspended.block(owner, room, content))
        }
    }

    @Test fun savedOrAutomaticallyComparedFirstKeysCannotSendOrCall() {
        for (comparison in ContactComparison.entries) for (automatic in listOf(false, true)) {
            val room = direct.copy(contactComparison = comparison, firstContact = true, automaticContactCheck = automatic)
            assertEquals(MAXIMUM_CONTACT_BLOCK, active.block(owner, room))
            assertEquals(MAXIMUM_CONTACT_BLOCK, active.block(owner, room, text()))
            assertEquals(MAXIMUM_CONTACT_BLOCK, active.block(owner, room, text().put(CALL_INVITE_KEY, JSONObject())))
        }
    }

    @Test fun changedUnverifiedAndIncompleteIdentitiesStayBlocked() {
        val invalid = listOf(direct.copy(contactComparison = ContactComparison.Changed),
            direct.copy(contactComparison = ContactComparison.Disagreement),
            direct.copy(contactComparison = ContactComparison.Unavailable),
            direct.copy(contactKeyChanged = true), direct.copy(contactKeyRevision = null),
            direct.copy(peerVerified = false), direct.copy(encrypted = false),
            direct.copy(membership = MessengerMembership.Invited), direct.copy(peerId = null),
            direct.copy(peerId = owner), direct.copy(id = ""), direct.copy(selfNotes = true))
        for (room in invalid) assertEquals(MAXIMUM_CONTACT_BLOCK, active.block(owner, room, text()))
        assertEquals(MAXIMUM_CONTACT_BLOCK, active.block("", direct))
    }

    @Test fun verifiedCallsAndTimedTextStillWork() {
        for (room in listOf(direct, direct.copy(contactComparison = ContactComparison.Same), notes)) {
            assertNull(active.block(owner, room))
            assertNull(active.block(owner, room, text()))
            assertNull(active.block(owner, room, timedTextContent("test", ChatExpiry.Hour)))
        }
        val call = text().put(CALL_INVITE_KEY, JSONObject())
        assertNull(active.block(owner, direct, call))
        assertNotNull(active.block(owner, notes, call))
    }

    @Test fun groupAndPrivateRosterPayloadsCannotTravelInDirectEnvelopes() {
        assertEquals(MAXIMUM_GROUP_BLOCK, active.block(owner, group, text()))
        for (key in listOf(PRIVATE_ROSTER_FIELD, GROUP_CALL_FIELD, PRIVATE_THREAD_FIELD,
                GROUP_REQUEST_FIELD, GROUP_PROFILE_FIELD, GROUP_LABEL_FIELD))
            assertEquals(key, MAXIMUM_GROUP_BLOCK, active.block(owner, direct, text().put(key, JSONObject())))
    }

    @Test fun attachmentsStayBlockedEvenOnVerifiedChatsAndNotes() {
        for (room in listOf(direct, notes)) {
            for (type in listOf("m.image", "m.video", "m.audio", "m.file"))
                assertEquals(type, MAXIMUM_MEDIA_BLOCK, active.block(owner, room, text().put("msgtype", type)))
            for (field in listOf("file", "url", "thumbnail_url", "thumbnail_file", "org.matrix.msc3245.voice",
                    VIEW_ONCE_FIELD, FORWARDED_FIELD, PROFILE_SHARE_FIELD))
                assertEquals(field, MAXIMUM_MEDIA_BLOCK, active.block(owner, room, text().put(field, JSONObject.NULL)))
            val timed = text().put(EXPIRY_FIELD, JSONObject().put("media", JSONObject()))
            assertEquals(MAXIMUM_MEDIA_BLOCK, active.block(owner, room, timed))
        }
    }

    @Test fun richContentAndDeliveryReceiptsCannotUseTextFallbacks() {
        for (key in listOf("geo_uri", SITE_PREVIEW_FIELD, POLL_FIELD, DEVICE_DELIVERY_FIELD))
            assertNotNull(key, active.block(owner, direct, text().put(key, JSONObject())))
        val pin = text().put("msgtype", "m.location")
        assertNotNull(active.block(owner, direct, pin))
        assertNotNull(active.block(owner, direct, text().put(EXPIRY_FIELD, JSONObject().put("card", pin))))
    }
}
