package com.vellivex.messenger

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerHostCallTest {
    private val host = "@host:chat.test"
    private val now = 1_800_000_000_000L
    private val expiry = now + CALL_REQUEST_LIFETIME
    private val invite = GroupLink(host, "z".repeat(32), expiry)
    private val guest = MessengerRoom("!first:chat.test", "Guest", "@first:chat.test", MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("first identity"))
    private val applicant = guest.copy(id = "!second:chat.test", peerId = "@second:chat.test",
        contactKeyRevision = ContactKeyRevision("second identity"))
    private val binding = checkNotNull(guest.callRequestBinding(host))

    @Test fun linksHaveSeparatePurposesAndNeverContainAnExistingRoomOrOtherGuest() {
        val url = invite.url()
        val restored = checkNotNull(parseGroupLink(url))
        assertEquals(host, restored.owner)
        assertEquals(invite.code, restored.code)
        assertEquals(expiry, restored.callExpires)
        assertTrue(restored.current(now))
        assertTrue(restored.current(expiry - 1))
        assertFalse(restored.current(expiry))
        assertFalse(restored.current(now - 60_001L))
        assertFalse(restored.current(-1L))
        assertNull(MessengerCallLink.parse(url))
        assertNull(vellivexInvitationContact(url))
        assertNull(matrixUserId(url))
        assertFalse(url.contains(guest.id))
        assertFalse(url.contains(checkNotNull(guest.peerId)))
        assertFalse(url.contains(binding))
        assertFalse(restored.toString().contains(invite.code))
        val longest = GroupLink("@" + "x".repeat(252) + ":t", invite.code, expiry)
        assertEquals(longest.url(), parseGroupLink(longest.url())?.url())
        val existing = GroupLink(host, invite.code)
        assertNull(parseGroupLink(existing.url())?.callExpires)
        assertNull(parseGroupLink(MessengerCallLink.create(guest, now)))
        for (bad in listOf(
            url.replace("https:", "http:"), url.replace("www.vellivex.com", "www.vellivex.com.test"),
            url.replace("/call-request/", "/group/"), url.replace(expiry.toString(), "0000000000000"),
            url.replace(expiry.toString(), "1"), url.replace(expiry.toString(), "-$expiry"),
            url + "/extra", url + "?admin=true", url.dropLast(1), url.replace("#/", "#%2F"),
            url.replace("/${invite.code}", "=/${invite.code}"), url + "x".repeat(449)
        )) assertNull(parseGroupLink(bad))
    }

    @Test fun encryptedRequestParsingKeepsTheLegacyPayloadStrictAndRejectsEdits() {
        val original = invite.request()
        val legacy = GroupLink(host, invite.code).request()
        val request = checkNotNull(readInvitationRequest(original))
        assertEquals(invite.code, request.code)
        assertEquals(expiry, request.callExpires)
        assertNull(readGroupRequest(original))
        assertEquals(invite.code, readGroupRequest(legacy))
        assertNull(checkNotNull(readInvitationRequest(legacy)).callExpires)
        assertFalse(request.toString().contains(invite.code))
        val expiryKey = "com.vellivex.call_request_expires.v1"
        assertNull(readInvitationRequest(invite.request().apply { remove(expiryKey) }))
        assertNull(readInvitationRequest(invite.request().put(expiryKey, expiry)))
        assertNull(readInvitationRequest(invite.request().put(expiryKey, "001")))
        assertNull(readInvitationRequest(invite.request().put("body", legacy.getString("body"))))
        assertNull(readInvitationRequest(invite.request().put(GROUP_REQUEST_FIELD, "bad")))
        for (extra in listOf("formatted_body", "m.new_content", "m.relates_to", "com.vellivex.forwarded",
            "com.vellivex.group_profile.v1", "microphone")) {
            assertNull(readInvitationRequest(invite.request().put(extra, JSONObject())))
        }
        val message = MessengerMessage("\$request", host, "request", now, false, MessengerDelivery.Received,
            groupRequest = request)
        assertFalse(message.canForward())
        assertFalse(message.canPinMessage())
    }

    @Test fun hostNeedsTwoDifferentLiveVerifiedContactsAndAnUnchangedChoice() {
        val proof = checkNotNull(readInvitationRequest(invite.request()))
        val active = ActiveGroupLink(invite.code, expiry, true, binding)
        fun review(first: MessengerRoom = guest, second: MessengerRoom = applicant,
            token: MessengerGroupRequest = proof, record: ActiveGroupLink = active) =
            callGroupReview(host, second, first, "\$event", token, record)
        val good = checkNotNull(review())
        assertEquals(guest.peerId, good.callCompanion)
        assertEquals(applicant.peerId, good.applicant)
        assertEquals(host, good.actor)
        assertEquals(guest.id, good.roomId)
        assertFalse(good.toString().contains(invite.code))
        assertNull(review(second = guest))
        assertNull(review(second = applicant.copy(peerId = guest.peerId)))
        assertNull(review(second = applicant.copy(peerId = host)))
        assertNull(review(second = applicant.copy(id = guest.id)))
        assertNull(review(first = guest.copy(id = "!another:chat.test")))
        assertNull(review(first = guest.copy(contactKeyRevision = ContactKeyRevision("changed"))))
        assertNotEquals(good, review(second = applicant.copy(contactKeyRevision = ContactKeyRevision("changed"))))
        assertNull(review(token = proof.copy(code = "q".repeat(32))))
        assertNull(review(token = proof.copy(callExpires = null)))
        assertNull(review(token = proof.copy(callExpires = expiry + 1)))
        assertNull(review(record = active.copy(once = false)))
        assertNull(review(record = active.copy(binding = "z".repeat(43))))
        for (unsafe in listOf(
            guest.copy(membership = MessengerMembership.Invited), guest.copy(isGroup = true), guest.copy(selfNotes = true),
            guest.copy(peerId = null), guest.copy(peerId = "@remote:other.test"), guest.copy(contactKeyRevision = null),
            guest.copy(peerVerified = false), guest.copy(encrypted = false), guest.copy(contactKeyChanged = true),
            guest.copy(contactComparison = ContactComparison.Disagreement), guest.copy(canPost = false)
        )) {
            assertNull(unsafe.callRequestBinding(host))
            assertNull(review(first = unsafe))
            assertNull(review(second = unsafe.copy(id = applicant.id)))
        }
    }

    @Test fun oneApprovalSurvivesRestartAndCannotReuseOrInvalidateOrdinaryLinks() {
        val root = Files.createTempDirectory("host-call").toFile()
        try {
            val links = GroupLinkStore(root)
            val group = "!existing:chat.test"
            val ordinary = links.issue(group, binding, now)
            val code = links.issueCall(host, binding, now)
            val active = checkNotNull(links.activeCall(host, now))
            assertEquals(code, active.code)
            assertEquals(expiry, active.expires)
            assertTrue(active.once)
            assertNull(links.active(host, now))
            assertNull(links.activeCall(group, now))
            assertNull(links.activeCall(host, now - 1))
            assertNull(links.activeCall(host, expiry))
            assertFalse(links.claimCall(host, active, "x".repeat(43), now))
            assertFalse(links.claimCall(host, active.copy(once = false), binding, now))
            assertFalse(links.claimCall(host, active, binding, expiry))
            assertFalse(links.claimCall("@other:chat.test", active, binding, now))
            assertTrue(links.decide("declined"))
            assertEquals(active, GroupLinkStore(root).activeCall(host, now))
            assertTrue(GroupLinkStore(root).claimCall(host, active, binding, expiry - 1))
            assertFalse(links.claimCall(host, active, binding, expiry - 1))
            assertNull(links.activeCall(host, now))
            assertNotEquals(code, links.issueCall(host, binding, now))
            val rotated = checkNotNull(links.activeCall(host, now))
            assertFalse(links.claimCall(host, active, binding, now))
            links.revokeCall(host)
            assertFalse(GroupLinkStore(root).claimCall(host, rotated, binding, now))
            assertEquals(ordinary, links.current(group, now))
        } finally { root.deleteRecursively() }
    }

    @Test fun malformedCallRecordsFailClosedAndContainNoIdentifiers() {
        val root = Files.createTempDirectory("host-record").toFile()
        try {
            val links = GroupLinkStore(root)
            links.issueCall(host, binding, now)
            val file = root.listFiles()!!.single()
            val current = file.readText()
            for (text in listOf(host, guest.id, checkNotNull(guest.peerId), "first identity")) {
                assertFalse(file.name.contains(text))
                assertFalse(current.contains(text))
            }
            for (value in listOf(current.replace(" once ", " reuse "), current.replace("Call", "Week"),
                current.replace("Call", "Hour"), current + " extra", current.replace(binding, "bad"))) {
                file.writeText(value)
                assertNull(links.activeCall(host, now))
            }
        } finally { root.deleteRecursively() }
    }
}
