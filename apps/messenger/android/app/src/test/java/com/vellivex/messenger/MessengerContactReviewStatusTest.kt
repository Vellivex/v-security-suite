package com.vellivex.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerContactReviewStatusTest {
    private val owner = "@me:example.test"
    private val checked = MessengerRoom("!review:example.test", "Display name", "@peer:example.test",
        MessengerMembership.Joined, encrypted = true, peerVerified = true, automaticContactCheck = true,
        contactKeyRevision = ContactKeyRevision("local-test"))
    private val first = checked.copy(firstContact = true)
    private val compared = first.copy(contactComparison = ContactComparison.Same, automaticContactCheck = false)
    private val state = MessengerState(userId = owner, connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready)

    @Test fun aFirstKeyOrSavedCodeIsNotIdentityVerification() {
        assertEquals(ContactReviewStatus.FirstKeys, first.contactReviewStatus())
        assertEquals(ContactReviewStatus.ComparedOnly, compared.contactReviewStatus())
        assertEquals(ContactReviewStatus.Unverified, compared.copy(peerVerified = false).contactReviewStatus())
        assertEquals(ContactReviewStatus.Unavailable, checked.copy(contactKeyRevision = null).contactReviewStatus())
        for (room in listOf(first, compared, checked.copy(peerVerified = false))) {
            assertTrue(room.contactReviewStatus().needsReview)
            assertFalse(room.contactReviewLabel().startsWith("Verified"))
        }
        assertFalse(checked.contactReviewStatus().needsReview)
        assertFalse(compared.copy(firstContact = false).contactReviewStatus().needsReview)
    }

    @Test fun warningsWinOverOldResultsAndFirstUseLabels() {
        for (room in listOf(checked, first, compared, compared.copy(peerVerified = false))) {
            val warning = room.copy(contactKeyChanged = true)
            assertEquals(ContactReviewStatus.KeyChanged, warning.contactReviewStatus())
            assertEquals(ContactReviewStatus.CodeChanged, warning.copy(contactComparison = ContactComparison.Changed).contactReviewStatus())
            assertEquals(ContactReviewStatus.Conflict, warning.copy(contactComparison = ContactComparison.Disagreement).contactReviewStatus())
            assertEquals(ContactReviewStatus.Unavailable, warning.copy(contactComparison = ContactComparison.Unavailable).contactReviewStatus())
        }
    }

    @Test fun actionableContactsComeBeforeApprovedPeersAndDuplicateWarningsArePreserved() {
        val unseen = first.copy(id = "!unknown", peerId = "@z:example.test", unread = true)
        val old = checked.copy(id = "!old", peerId = "@x:example.test")
        val warning = old.copy(contactComparison = ContactComparison.Changed)
        val list = state.copy(rooms = listOf(checked, old, unseen, warning))
        assertEquals(listOf(warning, unseen, checked), list.contactChecks(owner))
        assertEquals(2, list.contactChecks(owner).count { it.contactReviewStatus().needsReview })
        assertTrue(list.contactChecks(owner)[1].unread)
        assertTrue(list.copy(userId = "@other:example.test").contactChecks(owner).isEmpty())
    }

    @Test fun inspectingTheSameLineFourTimesOrOpeningInvalidLinesIsInsufficient() {
        for (index in 0..3) {
            assertFalse(List(4) { index }.toSet().inspectedEveryContactLine())
            assertFalse(((0..3).toSet() - index + 4).inspectedEveryContactLine())
        }
        assertTrue(setOf(3, 2, 0, 1).inspectedEveryContactLine())
        assertFalse(setOf(0, 1, 2).inspectedEveryContactLine())
        assertFalse(emptySet<Int>().inspectedEveryContactLine())
    }

    @Test fun changedOrUnconfirmedContactsRequireAnExplicitAcknowledgement() {
        assertNull(checked.comparisonPrompt(false, false))
        assertEquals(ContactComparisonPrompt.Unverified, first.comparisonPrompt(false, false))
        assertEquals(ContactComparisonPrompt.Unverified, checked.copy(peerVerified = false).comparisonPrompt(false, false))
        assertEquals(ContactComparisonPrompt.Changed, checked.copy(contactKeyChanged = true).comparisonPrompt(false, false))
        assertEquals(ContactComparisonPrompt.Changed, first.copy(contactComparison = ContactComparison.Changed).comparisonPrompt(false, false))
        val different = first.copy(contactComparison = ContactComparison.Disagreement)
        assertEquals(ContactComparisonPrompt.Conflict, different.comparisonPrompt(false, true))
        assertEquals(ContactComparisonPrompt.Older, different.comparisonPrompt(true, true))
        assertEquals(ContactComparisonPrompt.Mismatch, checked.comparisonPrompt(false, true))
    }

    @Test fun invalidOrUnresolvedComparisonsCannotBeSavedFromTheReview() {
        for (room in listOf(checked, first, checked.copy(contactComparison = ContactComparison.Changed))) {
            assertTrue(room.canReviewComparison(null))
            assertTrue(room.canReviewComparison(ContactCodeResult.Match))
            for (bad in ContactCodeResult.entries.filterNot { it == ContactCodeResult.Match })
                assertFalse(room.canReviewComparison(bad))
        }
        for (room in listOf(compared, checked.copy(isGroup = true), checked.copy(selfNotes = true),
            checked.copy(encrypted = false), checked.copy(peerId = null),
            checked.copy(membership = MessengerMembership.Invited),
            checked.copy(contactComparison = ContactComparison.Unavailable))) {
            assertFalse(room.canReviewComparison(null))
            assertFalse(room.canReviewComparison(ContactCodeResult.Match))
        }
    }

    @Test fun privateCopiesStopOnChangedIdentityStatusEvenWhenTheRoomAndRevisionAreUnchanged() {
        val second = checked.copy(id = "!other", peerId = "@other:example.test")
        val recipients = listOf(checked, second)
        assertTrue(state.copy(rooms = recipients).privateListReady(owner, recipients))
        for (change in listOf(first, checked.copy(automaticContactCheck = false), compared,
            checked.copy(peerVerified = false), checked.copy(contactComparison = ContactComparison.Disagreement))) {
            val live = state.copy(rooms = listOf(change, second))
            assertFalse(live.privateListReady(owner, recipients))
            assertFalse(live.matchesPrivateCopy(owner, checked))
        }
    }

    @Test fun includingFirstUseRecipientsRequiresTheExactApprovedList() {
        val second = checked.copy(id = "!other", peerId = "@other:example.test")
        assertTrue(listOf(checked, second).privateCopyAcknowledged(null))
        val chosen = listOf(first, second)
        assertFalse(chosen.privateCopyAcknowledged(null))
        assertTrue(chosen.privateCopyAcknowledged(chosen.toList()))
        assertFalse(chosen.privateCopyAcknowledged(chosen.reversed()))
        assertFalse(listOf(compared, second).privateCopyAcknowledged(chosen))
        assertFalse(listOf(first.copy(contactKeyRevision = ContactKeyRevision("different")), second)
            .privateCopyAcknowledged(chosen))
    }
}
