// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerSealedUiTest {
    private fun user(value: Char) = "@vx_" + value.toString().repeat(32) + ":messenger.vellivex.com"
    private val room = MessengerRoom("!direct:example", "Direct", user('b'), MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactComparison = ContactComparison.Same)
    private val signedIn = MessengerState(userId = user('a'), connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id)

    @Test fun menuRequiresProductionOriginPinAndAnActiveVerifiedDirectContact() {
        assertTrue(signedIn.canOpenSealedTexts(SEALED_ORIGIN, true))
        assertFalse(signedIn.canOpenSealedTexts(SEALED_ORIGIN, false))
        assertFalse(signedIn.canOpenSealedTexts(SEALED_ORIGIN + ".invalid", true))
        for (bad in listOf(room.copy(isGroup = true), room.copy(peerId = null), room.copy(selfNotes = true),
            room.copy(peerId = signedIn.userId), room.copy(peerId = "@vx_b:messenger.vellivex.com"),
            room.copy(peerId = user('b') + ".invalid"), room.copy(membership = MessengerMembership.Invited),
            room.copy(encrypted = false), room.copy(peerVerified = false), room.copy(firstContact = true),
            room.copy(contactKeyChanged = true), room.copy(contactComparison = ContactComparison.Changed),
            room.copy(contactComparison = ContactComparison.Disagreement),
            room.copy(contactComparison = ContactComparison.Unavailable))) {
            assertFalse(signedIn.copy(rooms = listOf(bad)).canOpenSealedTexts(SEALED_ORIGIN, true))
        }
        for (bad in listOf(signedIn.copy(userId = null), signedIn.copy(userId = "@a:example"),
            signedIn.copy(connection = MessengerConnection.Offline), signedIn.copy(selectedRoomId = null),
            signedIn.copy(recovery = MessengerRecovery.Checking),
            signedIn.copy(verification = MessengerVerification(user('b'), MessengerVerificationStage.Incoming)))) {
            assertFalse(bad.canOpenSealedTexts(SEALED_ORIGIN, true))
        }
    }

    private fun view(mine: TransparencyStatus = TransparencyStatus.Match,
        peer: TransparencyStatus = TransparencyStatus.Match, compared: Boolean = true, root: String = "root",
        status: SealedStatus? = SealedStatus(true, true, false, false, "note"),
        rows: List<PrivateText> = emptyList()) = PrivateView(mine, peer, 2, root, false, compared, status, rows)

    @Test fun composerRequiresManualChecksBothCurrentKeysAndTwoReadyMailboxes() {
        assertTrue(view().canExchange)
        assertFalse(view(compared = false).canExchange)
        assertFalse(view(root = "").canExchange)
        for (bad in TransparencyStatus.entries.filterNot { it == TransparencyStatus.Match }) {
            assertFalse(view(mine = bad).canExchange)
            assertFalse(view(peer = bad).canExchange)
        }
        for (bad in listOf(null, SealedStatus(true, false, false, false, "note"),
            SealedStatus(false, true, false, false, "note"), SealedStatus(true, true, false, true, "note"),
            SealedStatus(true, true, false, false, ""), SealedStatus(true, true, false, false, null))) {
            assertFalse(view(status = bad).canExchange)
        }
    }

    @Test fun expiryRemovesPlaintextExactlyOnDeadlineAndClockRollbackCannotRestoreIt() {
        val first = PrivateText(false, "private timed message", 10L)
        val second = PrivateText(true, "second", 11L)
        val regular = PrivateText(true, "regular", Long.MAX_VALUE)
        val all = view(rows = listOf(first, second, regular))
        assertSame(all, all.liveOnly(9))
        val filtered = all.liveOnly(10)
        assertEquals(listOf(second, regular), filtered.lines)
        assertSame(filtered, filtered.liveOnly(1))
        assertSame(all.status, filtered.status)
        assertEquals(listOf(regular), filtered.liveOnly(11).lines)
        assertFalse(all.toString().contains(first.text))
        assertFalse(first.toString().contains(first.text))
    }
}
