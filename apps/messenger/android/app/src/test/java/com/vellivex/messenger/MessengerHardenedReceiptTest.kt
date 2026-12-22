package com.vellivex.messenger

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessengerHardenedReceiptTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val user = "@fixture:example.test"
    private val encode = Base64.getUrlEncoder().withoutPadding()
    private fun ticket(sku: String = HardenedReceipt.SKU, issued: String = "100", expiry: String = "200"): String {
        val body = "$sku\n$user\n$issued\n$expiry"
        val encoded = "VXH1." + encode.encodeToString(body.toByteArray())
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(encoded.toByteArray()) }.sign()
        return encoded + "." + encode.encodeToString(sig)
    }

    @Test fun refreshWaitsForActualIssueTimeWithoutMovingEitherBoundary() {
        val signed = ticket()
        var time = 98L
        var waits = 0
        assertEquals(true, HardenedReceipt.awaitIssueTime(signed, user, keys.public.encoded, { time }) { delay ->
            waits++
            assertEquals(2000L, delay)
            assertNull(HardenedReceipt.expiresAt(signed, user, keys.public.encoded, time))
            time = 100L
        })
        assertEquals(1, waits)
        assertEquals(200L, HardenedReceipt.expiresAt(signed, user, keys.public.encoded, time))
        assertEquals(true, HardenedReceipt.awaitIssueTime(signed, user, keys.public.encoded, { time }) { error("already valid") })
        for (after in listOf(90L, 99L, 200L)) {
            time = 99L
            assertEquals(false, HardenedReceipt.awaitIssueTime(signed, user, keys.public.encoded, { time }) { time = after })
        }
    }

    @Test fun invalidOrDistantReceiptsCannotCauseWaitsOrUnlock() {
        fun refuses(value: String, now: Long, account: String = user) {
            assertEquals(false, HardenedReceipt.awaitIssueTime(value, account, keys.public.encoded, { now }) { error("unexpected wait") })
        }
        refuses(ticket(), 97L)
        refuses(ticket(), 200L)
        refuses(ticket(), 99L, "@other:example.test")
        refuses(ticket() + "=", 99L)
        refuses(ticket(expiry = "100"), 99L)
        refuses(ticket(expiry = "9999999"), 99L)
        refuses(ticket(), Long.MIN_VALUE)
    }

    @Test fun interruptedRefreshStopsBeforeActivationAndRestoresInterrupt() {
        try {
            assertEquals(false, HardenedReceipt.awaitIssueTime(ticket(), user, keys.public.encoded, { 99L }) { throw InterruptedException() })
            assertEquals(true, Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun acceptsOnlyMatchingSignedUnexpiredOfflineReceipt() {
        val signed = ticket()
        assertEquals(200L, HardenedReceipt.expiresAt(signed, user, keys.public.encoded, 100))
        assertNull(HardenedReceipt.expiresAt(signed, user, keys.public.encoded, 200))
        assertNull(HardenedReceipt.expiresAt(signed, user, keys.public.encoded, 99))
        assertNull(HardenedReceipt.expiresAt(signed, "@else:example.test", keys.public.encoded, 101))
        assertNull(HardenedReceipt.expiresAt(signed + "=", user, keys.public.encoded, 101))
        assertNull(HardenedReceipt.expiresAt(ticket("different"), user, keys.public.encoded, 101))
        assertNull(HardenedReceipt.expiresAt(ticket(issued = "0100"), user, keys.public.encoded, 101))
        val forged = ticket(expiry = "999").substringBeforeLast('.') + "." + signed.substringAfterLast('.')
        assertNull(HardenedReceipt.expiresAt(forged, user, keys.public.encoded, 101))
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertNull(HardenedReceipt.expiresAt(signed, user, other.public.encoded, 101))
    }
}
