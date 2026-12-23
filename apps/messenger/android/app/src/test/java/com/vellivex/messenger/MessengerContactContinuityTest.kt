package com.vellivex.messenger

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessengerContactContinuityTest {
    private val owner = "@owner:example.test"
    private val peer = "@peer:example.test"
    private fun key(seed: Int) = Base64.getEncoder().withoutPadding()
        .encodeToString(ByteArray(32) { (it + seed).toByte() })
    private val code = MessengerContactCode.from(owner, key(1), peer, key(2))
    private val fresh = ComparedContactCodes()
    private val local = fresh.observeVerified(peer, code, true, null)
    private val manual = fresh.remember(peer, code, code)
    private val room = MessengerRoom("!dm:example.test", "Contact", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision(key(2)),
        automaticContactCheck = true)

    @Test fun lossOfLocalVerificationBlocksBothInheritedAndPreviouslySavedTrust() {
        for (saved in listOf(fresh, local, manual)) for (direct in listOf(true, false)) {
            assertEquals(ContactComparison.Unavailable, saved.beforeLocalCheck(peer, false, direct, null))
            for (hold in listOf(ContactComparison.Disagreement, ContactComparison.Changed)) {
                assertEquals(hold, saved.beforeLocalCheck(peer, false, direct, hold))
                if (peer in saved) {
                    val restored = ComparedContactCodes.decode(saved.flag(peer, hold).encode())
                    assertEquals(hold, restored.beforeLocalCheck(peer, false, direct, ContactComparison.Unavailable))
                    assertEquals(hold, restored.compare(peer, code))
                }
            }
        }
    }

    @Test fun groupOnlyReadsNeverEnrolButKnownPeersStillRequireBothKeys() {
        assertEquals(ContactComparison.None, fresh.beforeLocalCheck(peer, true, false, null))
        assertFalse(peer in fresh)
        assertNull(fresh.beforeLocalCheck(peer, true, true, null))
        for (hold in listOf(ContactComparison.Unavailable, ContactComparison.Disagreement, ContactComparison.Changed))
            assertEquals(hold, fresh.beforeLocalCheck(peer, true, true, hold))
        for (saved in listOf(local, manual)) {
            assertNull(saved.beforeLocalCheck(peer, true, false, null))
            assertNull(saved.beforeLocalCheck(peer, true, true, null))
            assertEquals(ContactComparison.Unavailable, saved.compare(peer, null))
            assertEquals(ContactComparison.Same, saved.compare(peer, code))
            assertEquals(ContactComparison.Changed, saved.compare(peer, MessengerContactCode.from(owner, key(3), peer, key(2))))
            assertEquals(ContactComparison.Changed, saved.compare(peer, MessengerContactCode.from(owner, key(1), peer, key(3))))
            assertEquals(saved === manual, saved.permitsDirectoryRefresh(peer))
        }
    }

    @Test fun directSendCannotFollowAReplacementKeyEvenWhenSeparatelyVerified() {
        val compared = room.copy(automaticContactCheck = false, contactComparison = ContactComparison.Same)
        assertTrue(room.sameVerifiedContact(compared))
        assertTrue(compared.sameVerifiedContact(room.copy(contactKeyRevision = ContactKeyRevision(key(2)))))
        for (changed in listOf(
            room.copy(contactKeyRevision = ContactKeyRevision(key(3))),
            room.copy(contactKeyRevision = null), room.copy(id = "!other:example.test"),
            room.copy(peerId = "@other:example.test"), room.copy(peerId = null),
            room.copy(isGroup = true), room.copy(selfNotes = true), room.copy(encrypted = false),
            room.copy(membership = MessengerMembership.Invited), room.copy(contactKeyChanged = true),
            compared.copy(peerVerified = false), room.copy(contactComparison = ContactComparison.Unavailable),
            room.copy(contactComparison = ContactComparison.Changed), room.copy(contactComparison = ContactComparison.Disagreement)
        )) {
            assertFalse(room.sameVerifiedContact(changed))
            assertFalse(changed.sameVerifiedContact(room))
        }
        val unknown = room.copy(contactKeyRevision = null)
        assertFalse(unknown.sameVerifiedContact(unknown))
    }

    @Test fun warningSupersedesLocalAndSavedLabelsAndInvalidatesEarlierScans() {
        assertEquals("Verified · Checked locally", room.contactCheckLabel())
        val compared = room.copy(automaticContactCheck = false, contactComparison = ContactComparison.Same)
        assertEquals("Verified · Saved code matches", compared.contactCheckLabel())
        assertEquals("Contact not verified", compared.copy(peerVerified = false).contactCheckLabel())
        assertEquals("Contact key changed", room.copy(contactKeyChanged = true).contactCheckLabel())
        val warnings = mapOf(
            ContactComparison.Changed to "Contact code changed",
            ContactComparison.Unavailable to "Key check unavailable",
            ContactComparison.Disagreement to "Contact keys disagree"
        )
        for ((state, label) in warnings) {
            assertEquals(label, room.copy(contactComparison = state).contactCheckLabel())
            assertEquals(label, compared.copy(contactComparison = state).contactCheckLabel())
        }
        for (start in ContactComparison.entries) for (current in ContactComparison.entries)
            assertEquals(current in warnings && start != current, current.invalidatesContactReview(start))
    }

    @Test fun accountChecksOnlyInvalidateAnEstablishedVerificationAndCannotAcceptARollback() {
        val previous = ContactKeyRevision(key(1))
        val replacement = ContactKeyRevision(key(5))
        val check = AccountIdentityCheck()
        assertFalse(check.changed(replacement, trusted = false))
        assertFalse(check.changed(null, trusted = true))
        assertFalse(check.changed(previous, trusted = true))
        assertFalse(check.changed(null, trusted = false))
        assertFalse(check.changed(ContactKeyRevision(key(1)), trusted = true))
        assertTrue(check.changed(replacement, trusted = false))
        assertTrue(check.changed(previous, trusted = true))
        assertTrue(check.changed(replacement, trusted = true))
        assertTrue(check.changed(replacement, trusted = true))
        check.recorded()
        assertFalse(check.changed(replacement, trusted = true))
        assertTrue(check.changed(previous, trusted = true))

        val other = "@second:example.test"
        val second = MessengerContactCode.from(owner, key(1), other, key(4))
        val saved = local.remember(other, second, second)
        val reopened = ComparedContactCodes.decode(saved.accountChanged().encode())
        for (user in listOf(peer, other)) {
            assertFalse(reopened.automatic(user))
            assertFalse(reopened.permitsDirectoryRefresh(user))
            assertEquals(ContactComparison.Changed, reopened.compare(user, if (user == peer) code else second))
        }
        assertSame(reopened, reopened.accountChanged())
        assertSame(fresh, fresh.accountChanged())
        assertEquals(ContactComparison.Disagreement,
            saved.flag(other, ContactComparison.Disagreement).accountChanged().compare(other, second))
        val rechecked = reopened.remember(peer, code, code)
        assertEquals(ContactComparison.Same, rechecked.compare(peer, code))
        assertEquals(ContactComparison.Changed, rechecked.compare(other, second))
    }

}
