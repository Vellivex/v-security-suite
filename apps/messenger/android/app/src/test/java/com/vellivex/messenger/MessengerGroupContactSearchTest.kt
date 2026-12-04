package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerGroupContactSearchTest {
    private val contact = MessengerRoom("!direct:fixture", "Garden Club", "@river:fixture",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)

    @Test fun searchesDisplayNameAndAccountWithoutExactCaseOrOuterWhitespace() {
        assertTrue(groupContactMatches(contact, "  gArDeN  "))
        assertTrue(groupContactMatches(contact, "@RiVer"))
        assertTrue(groupContactMatches(contact, "   "))
        assertFalse(groupContactMatches(contact, "other member"))
        assertFalse(groupContactMatches(contact, "!direct"))
    }
}
