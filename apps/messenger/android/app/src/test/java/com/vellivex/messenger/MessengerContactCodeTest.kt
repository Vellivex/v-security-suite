package com.vellivex.messenger

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessengerContactCodeTest {
    private val alice = "@one:example.test"
    private val bob = "@two:example.test"
    private fun key(n: Int) = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + n).toByte() })
    private val a = MessengerContactCode.from(alice, key(0), bob, key(1))
    private val b = MessengerContactCode.from(bob, key(1), alice, key(0))

    @Test fun replacingEvenAnUnverifiedKeyInvalidatesTheDisplayedCode() {
        val original = ContactKeyRevision(key(2))
        val same = ContactKeyRevision(key(2))
        assertEquals(original, same)
        assertEquals(original.hashCode(), same.hashCode())
        assertNotEquals(original, ContactKeyRevision(key(3)))
        assertFalse(original.toString().contains(key(2)))
    }

    @Test fun oppositeDirectionsMatchWithoutSendingIdentifiers() {
        assertEquals(a.display, b.display)
        assertEquals(64, a.digits.length)
        assertNotEquals(a.qr, b.qr)
        assertFalse(a.qr.contains(bob))
        assertFalse(a.qr.contains(key(1)))
        assertEquals(ContactCodeResult.Match, b.check(a.qr, b))
        assertEquals(ContactCodeResult.Match, a.check(b.qr, a))
        assertEquals(ContactCodeResult.Own, b.check(b.qr, b))
    }

    @Test fun changedIdentitiesAndOldScreensFailClosed() {
        val replacement = MessengerContactCode.from(alice, key(0), bob, key(2))
        assertEquals(ContactCodeResult.Stale, a.check(b.qr, replacement))
        assertEquals(ContactCodeResult.Stale, a.check(b.qr, null))
        assertEquals(ContactCodeResult.Mismatch, replacement.check(b.qr, replacement))
        assertNotEquals(a.digits, MessengerContactCode.from(alice, key(1), bob, key(0)).digits)
        assertNotEquals(a.digits, MessengerContactCode.from(alice, key(0), "@else:example.test", key(1)).digits)
    }

    @Test fun unrelatedCodesAndMalformedKeysAreRejected() {
        for (wrong in listOf("", null, "https://example.test", b.qr + " ", b.qr.lowercase(), b.qr.dropLast(1))) {
            assertEquals(ContactCodeResult.Invalid, a.check(wrong, a))
        }
        for (invalid in listOf("", key(1).drop(1), "Z".repeat(44), key(0), "not a key")) {
            assertTrue(runCatching { MessengerContactCode.from(alice, key(0), bob, invalid) }.isFailure)
        }
        assertTrue(runCatching { MessengerContactCode.from(alice, key(0), alice, key(1)) }.isFailure)
        assertEquals(a.qr, MessengerContactCode.from(alice, key(0) + "=", bob, key(1)).qr)
    }
}
