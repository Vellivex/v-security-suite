// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerProtectionStatusTest {
    private val direct = MessengerRoom("!room:test", "Contact", "@peer:test", MessengerMembership.Joined,
        encrypted = true, peerVerified = true, automaticContactCheck = true, firstContact = true)

    @Test fun firstUseAndSavedComparisonDoNotAssertPersonalVerification() {
        assertEquals("Identity not confirmed", direct.contactCheckLabel())
        assertEquals("Setting up encryption…", direct.automaticStatus(true))
        assertEquals("Waiting for connection", direct.automaticStatus(false))
        val ready = direct.copy(automaticReady = true)
        assertEquals("Post-quantum encryption", ready.automaticStatus(true))
        assertTrue(requireNotNull(ready.identityReminder()).contains("first keys"))
        assertEquals("Saved code matches", ready.copy(contactComparison = ContactComparison.Same).contactCheckLabel())
        assertEquals("Verified · Checked locally", ready.copy(firstContact = false).contactCheckLabel())
        assertNull(ready.copy(firstContact = false).identityReminder())
    }

    @Test fun groupAndLocalNotesExplainDifferentProtection() {
        val group = direct.copy(isGroup = true, peerId = null, automaticReady = true)
        assertTrue(group.protectionExplanation(true).contains("each joined member"))
        assertTrue(requireNotNull(group.identityReminder()).contains("Some members"))
        val reader = group.copy(canPost = false, automaticReady = false)
        assertEquals("Only admins can post",reader.automaticStatus(true))
        assertTrue(reader.protectionExplanation(true).contains("automatically"))
        assertNull(reader.copy(contactKeyChanged = true).automaticStatus(true))
        val notes = direct.copy(selfNotes = true, peerId = null, automaticReady = true)
        assertEquals("Encrypted on this phone", notes.automaticStatus(true))
        assertFalse(notes.protectionExplanation(true).contains("post-quantum"))
        assertNull(notes.identityReminder())
    }

    @Test fun warningsAndMissingKeysOverrideEarlierReadiness() {
        val ready = direct.copy(automaticReady = true)
        val blocked = listOf(ready.copy(membership = MessengerMembership.Invited), ready.copy(peerVerified = false),
            ready.copy(encrypted = false), ready.copy(contactKeyChanged = true)) +
            ContactComparison.entries.filter { it.requiresCheck }.map { ready.copy(contactComparison = it) }
        for (room in blocked) {
            assertNull(room.automaticStatus(true))
            assertFalse(room.protectionExplanation(true).contains("post-quantum"))
        }
    }
}
