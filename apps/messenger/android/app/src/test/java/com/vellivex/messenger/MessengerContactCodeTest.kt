package com.vellivex.messenger

import java.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class MessengerContactCodeTest {
    private val alice = "@one:example.test"
    private val bob = "@two:example.test"
    private fun key(n: Int) = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + n).toByte() })
    private val a = MessengerContactCode.from(alice, key(0), bob, key(1))
    private val b = MessengerContactCode.from(bob, key(1), alice, key(0))

    @Test fun onlyAnUnavailableSavedCheckCanRecoverAfterOpeningDuringRestore() {
        val transient = ContactComparison.Unavailable
        val room = MessengerRoom("room", "Title", bob, MessengerMembership.Joined, true, false,
            contactComparison = transient)
        fun eligible(snapshot: MessengerRoom = room, hold: ContactComparison? = transient) =
            snapshot.retrySavedComparison("room", true, true, hold, false)
        assertFalse(room.retrySavedComparison("room", false, true, transient, false))
        assertTrue(eligible())
        assertFalse(room.retrySavedComparison(null, true, true, transient, false))
        assertFalse(room.retrySavedComparison("other", true, true, transient, false))
        assertFalse(room.retrySavedComparison("room", true, false, transient, false))
        assertFalse(room.retrySavedComparison("room", true, true, transient, true))
        for (other in ContactComparison.entries.filterNot { it == transient }) {
            assertFalse(eligible(hold = other))
            assertFalse(eligible(room.copy(contactComparison = other)))
        }
        assertFalse(eligible(hold = null))
        assertFalse(eligible(room.copy(contactKeyChanged = true)))
        assertFalse(eligible(room.copy(encrypted = false)))
        assertFalse(eligible(room.copy(isGroup = true)))
        assertFalse(eligible(room.copy(selfNotes = true)))
        assertFalse(eligible(room.copy(peerId = null)))
        assertFalse(eligible(room.copy(membership = MessengerMembership.Invited)))
        val saved = ComparedContactCodes().remember(bob, a, a)
        assertEquals(transient, saved.compare(bob, a, transient))
        assertEquals(ContactComparison.Same, saved.compare(bob, a))
        val changed = MessengerContactCode.from(alice, key(0), bob, key(3))
        assertEquals(ContactComparison.Changed, saved.compare(bob, changed))
    }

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

    @Test fun savingAMatchCannotUnlockSendingAndAWarningAlwaysPausesIt() {
        for (comparison in ContactComparison.entries) for (verified in listOf(false, true)) {
            val room = MessengerRoom("!test:example.test", "Test", bob, MessengerMembership.Joined,
                encrypted = true, peerVerified = verified, contactComparison = comparison)
            val state = MessengerState(userId = alice, connection = MessengerConnection.Synced,
                recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id)
            assertEquals(verified && comparison in setOf(ContactComparison.None, ContactComparison.Same), state.canSend)
        }
    }

    @Test fun savedComparisonsDetectEitherIdentityChangingAndKeepUncertainResultsPaused() {
        val saved = ComparedContactCodes().remember(bob, a, a)
        val loaded = ComparedContactCodes.decode(saved.encode())
        assertTrue(saved.sameRecords(loaded))
        assertEquals(ContactComparison.None, loaded.compare(alice, null))
        assertEquals(ContactComparison.Same, loaded.compare(bob, a))
        assertEquals(ContactComparison.Disagreement, loaded.compare(bob, a, ContactComparison.Disagreement))
        assertEquals(ContactComparison.Unavailable, loaded.compare(bob, null))
        for (changed in listOf(MessengerContactCode.from(alice, key(2), bob, key(1)),
            MessengerContactCode.from(alice, key(0), bob, key(2)))) {
            assertEquals(ContactComparison.Changed, loaded.compare(bob, changed))
            assertTrue(runCatching { loaded.remember(bob, a, changed) }.isFailure)
            assertEquals(ContactComparison.Same, loaded.remember(bob, changed, changed).compare(bob, changed))
        }
        assertFalse(saved.toString().contains(bob))
        for (status in ContactComparison.entries)
            assertEquals(status != ContactComparison.None && status != ContactComparison.Same, status.requiresCheck)
    }

    @Test fun ownSideMustStillBeCurrentAndStorageMustBeWellFormed() {
        val saved = ComparedContactCodes()
        assertTrue(runCatching { saved.remember(bob, a, null) }.isFailure)
        assertTrue(runCatching { saved.remember(bob, a, b) }.isFailure)
        for ((id, hash) in listOf(bob to a.digits.take(63), bob to "0".repeat(63) + "G", "other" to a.digits)) {
            val data = JSONObject().put(id, hash).toString().encodeToByteArray()
            assertTrue(runCatching { ComparedContactCodes.decode(data) }.isFailure)
        }
    }

    private fun record(id: String, value: String) = JSONObject().put("user_id", id)
        .put("usage", JSONArray().put("master")).put("keys", JSONObject().put("ed25519:$value", value))

    private fun reply() = JSONObject().put("failures", JSONObject()).put("master_keys", JSONObject()
        .put(alice, record(alice, key(0))).put(bob, record(bob, key(1))))

    @Test fun directoryMustReturnBothAccountMasterKeysAndNoErrors() {
        assertEquals(a.qr, directoryContactCode(alice, bob, reply()).qr)
        val replacement = reply().also { it.getJSONObject("master_keys").put(bob, record(bob, key(2))) }
        assertNotEquals(a.qr, directoryContactCode(alice, bob, replacement).qr)
        val invalid = listOf(
            reply().put("failures", JSONObject().put("example.test", "offline")),
            reply().also { it.getJSONObject("master_keys").remove(bob) },
            reply().also { it.getJSONObject("master_keys").getJSONObject(bob).put("user_id", alice) },
            reply().also { it.getJSONObject("master_keys").getJSONObject(bob).put("usage", JSONArray().put("self_signing")) },
            reply().also { it.getJSONObject("master_keys").getJSONObject(alice)
                .put("keys", JSONObject().put("ed25519:" + key(1), key(0))) },
            reply().also { it.getJSONObject("master_keys").getJSONObject(bob).getJSONObject("keys")
                .put("ed25519:" + key(2), key(2)) },
        )
        for (value in invalid) assertTrue(runCatching { directoryContactCode(alice, bob, value) }.isFailure)
    }
}
