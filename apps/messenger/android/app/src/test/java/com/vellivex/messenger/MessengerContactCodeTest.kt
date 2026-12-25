package com.vellivex.messenger

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

    @Test fun strictComparisonRequiresBothCurrentKeysAndAnExplicitChoice() {
        val expected = "C635102239C9F07C468EB661D0A0AD02046425855326F369C86A46DA7F8C66A9"
        assertEquals("VELLIVEX:CONTACT:1/0/$expected", a.qr)
        assertEquals("VELLIVEX:CONTACT:1/1/$expected", b.qr)
        val auto = ComparedContactCodes().observeVerified(bob, a, true, null)
        assertFalse(auto.explicitlyCompared(bob, auto.compare(bob, a), null, false))
        val manual = ComparedContactCodes.decode(auto.remember(bob, a, a).encode())
        assertTrue(manual.explicitlyCompared(bob, manual.compare(bob, a), null, false))
        for (changed in listOf(MessengerContactCode.from(alice, key(3), bob, key(1)),
            MessengerContactCode.from(alice, key(0), bob, key(3)), null)) {
            assertFalse(manual.explicitlyCompared(bob, manual.compare(bob, changed), null, false))
        }
        assertFalse(manual.explicitlyCompared(bob, ContactComparison.Same, ContactComparison.Unavailable, false))
        assertFalse(manual.explicitlyCompared(bob, ContactComparison.Same, null, true))
        assertFalse(manual.flag(bob, ContactComparison.Changed)
            .explicitlyCompared(bob, ContactComparison.Same, null, false))
    }

    @Test fun anEarlierPairRequiresSeparateAcknowledgementAfterRestart() {
        val changed = MessengerContactCode.from(alice, key(0), bob, key(2))
        val seen = ComparedContactCodes().observeVerified(bob, a, true, null)
        val replacement = seen.remember(bob, changed, changed)
        val saved = ComparedContactCodes.decode(replacement.flag(bob, ContactComparison.Disagreement).encode())
        assertTrue(saved.revisited(bob, a))
        assertFalse(saved.revisited(bob, changed))
        assertFalse(saved.revisited(alice, a))
        assertFalse(saved.permitsDirectoryRefresh(bob))
        assertEquals(ContactComparison.Changed, saved.compare(bob, a))
        assertEquals(ContactComparison.Disagreement, saved.compare(bob, changed))
        assertTrue(runCatching { saved.remember(bob, a, a) }.isFailure)
        assertTrue(runCatching { saved.remember(bob, a, changed, true) }.isFailure)
        assertTrue(runCatching { saved.remember(bob, changed, changed, true) }.isFailure)
        val back = saved.remember(bob, a, a, true)
        assertTrue(back.sameRecords(ComparedContactCodes.decode(back.encode())))
        assertFalse(back.revisited(bob, a))
        assertTrue(back.revisited(bob, changed))
        assertEquals(ContactComparison.Same, back.compare(bob, a))
        assertTrue(back.remember(bob, a, a).sameRecords(back))
        assertFalse(back.toString().contains(changed.digits))
    }

    @Test fun priorPairsAreBoundedAndMalformedHistoryFailsClosed() {
        val codes = (1..11).map { MessengerContactCode.from(alice, key(it), bob, key(it + 1)) }
        var records = ComparedContactCodes()
        for (code in codes) records = records.remember(bob, code, code)
        val restored = ComparedContactCodes.decode(records.encode())
        for ((index, code) in codes.withIndex()) assertEquals(index in 2..9, restored.revisited(bob, code))
        assertFalse(records.encode().decodeToString().contains(key(5)))
        for (list in listOf(emptyList(), listOf("invalid"), listOf(codes.last().digits),
            listOf(a.digits, a.digits), codes.take(9).map { it.digits }, listOf(1))) {
            val broken = JSONObject(records.encode().decodeToString())
            broken.getJSONObject(bob).put("replaced", JSONArray(list))
            assertTrue(runCatching { ComparedContactCodes.decode(broken.toString().encodeToByteArray()) }.isFailure)
        }
    }

    @Test fun localContinuityCannotGrantTrustReplaceManualChecksOrClearWarnings() {
        val fresh = ComparedContactCodes()
        val changed = MessengerContactCode.from(alice, key(0), bob, key(2))
        assertSame(fresh, fresh.observeVerified(bob, a, false, null))
        assertSame(fresh, fresh.observeVerified(bob, null, true, null))
        for (hold in ContactComparison.entries) assertSame(fresh, fresh.observeVerified(bob, a, true, hold))
        val saved = ComparedContactCodes.decode(fresh.observeVerified(bob, a, true, null).encode())
        assertTrue(saved.automatic(bob))
        assertEquals(ContactComparison.Same, saved.compare(bob, a))
        assertSame(saved, saved.observeVerified(bob, changed, true, null))
        assertEquals(ContactComparison.Changed, saved.compare(bob, changed))
        val warned = ComparedContactCodes.decode(saved.flag(bob, ContactComparison.Changed).encode())
        assertFalse(warned.automatic(bob))
        assertSame(warned, warned.observeVerified(bob, a, true, null))
        assertEquals(ContactComparison.Changed, warned.compare(bob, a))
        val manual = saved.remember(bob, a, a)
        assertFalse(manual.automatic(bob))
        assertSame(manual, manual.observeVerified(bob, changed, true, null))
        assertEquals(ContactComparison.Changed, manual.compare(bob, changed))
        for (bad in listOf(false, "true", 1)) {
            val invalid = JSONObject().put(bob, JSONObject().put("automatic", bad).put("digest", a.digits))
            assertTrue(runCatching { ComparedContactCodes.decode(invalid.toString().encodeToByteArray()) }.isFailure)
        }
    }

    @Test fun automaticChecksRecoverOfflineWithoutOptingIntoDirectoryQueries() {
        val local = ComparedContactCodes().observeVerified(bob, a, true, null)
        assertFalse(local.permitsDirectoryRefresh(alice))
        assertFalse(local.permitsDirectoryRefresh(bob))
        assertEquals(ContactComparison.Unavailable, local.compare(bob, null))
        val restored = ComparedContactCodes.decode(local.encode())
        assertFalse(restored.permitsDirectoryRefresh(bob))
        assertEquals(ContactComparison.Same, restored.compare(bob, a))
        val manual = restored.remember(bob, a, a)
        assertTrue(manual.permitsDirectoryRefresh(bob))
        for (problem in listOf(ContactComparison.Changed, ContactComparison.Disagreement))
            for (prior in listOf(restored, manual)) {
                val warning = ComparedContactCodes.decode(prior.flag(bob, problem).encode())
                assertFalse(warning.permitsDirectoryRefresh(bob))
                assertEquals(problem, warning.compare(bob, a))
                assertTrue(warning.remember(bob, a, a).permitsDirectoryRefresh(bob))
            }
    }

    @Test fun privateNotesStayOutOfSharedProfilesAndFailClosedOnKeyChange() {
        val rev = ContactKeyRevision(key(1))
        val chat = MessengerRoom("!dm:example.test", "Visible", bob, MessengerMembership.Joined,
            encrypted = true, peerVerified = true, contactKeyRevision = rev)
        val card = PrivateContact(rev.localReference(), "North", "Private reminder")
        val inbox = PersonalInbox(name = "Public", privateContacts = mapOf(bob to card))
        val contacts = PersonalInbox.parse(inbox.serialize()).privateContacts
        assertEquals(card, chat.privateContact(contacts))
        assertEquals("North", chat.privateNickname(contacts))
        assertFalse(card.toString().contains("North"))
        assertTrue(ProfileCopy(name = "Public").matchesSaved(inbox))
        assertFalse(ProfileCopy(name = "North").matchesSaved(inbox))
        fun search(item: MessengerRoom, query: String) = visibleInboxRooms(listOf(item), InboxView.All, emptySet(), query, contacts = contacts)
        assertEquals(listOf(chat), search(chat, "norTh"))
        assertTrue(search(chat, "reminder").isEmpty())
        for (unavailable in listOf(chat.copy(peerVerified = false), chat.copy(encrypted = false),
            chat.copy(contactKeyRevision = ContactKeyRevision(key(2))), chat.copy(membership = MessengerMembership.Invited),
            chat.copy(contactComparison = ContactComparison.Changed), chat.copy(isGroup = true), chat.copy(selfNotes = true),
            chat.copy(contactKeyChanged = true), chat.copy(peerId = alice))) {
            assertNull(unavailable.privateContact(contacts))
            assertTrue(search(unavailable, "North").isEmpty())
        }
        for (bad in listOf("fake\u202E", "@other", "tab\tname", "n".repeat(51)))
            assertTrue(runCatching { card.copy(nickname = bad) }.isFailure)
        assertTrue(runCatching { card.copy(note = "x".repeat(501)) }.isFailure)
        assertTrue(PersonalInbox.parse(inbox.copy(privateContacts = emptyMap()).serialize()).privateContacts.isEmpty())
    }

    // NV21 with the QR in the middle of an otherwise uninteresting viewfinder.
    private fun preview(value: String, rotations: Int = 0): ByteArray {
        val bits = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 320, 320)
        val frame = ByteArray(640 * 480 * 3 / 2) { if (it < 640 * 480) 110 else 127 }
        for (y in 0 until 320) for (x in 0 until 320) {
            val black = when (rotations) {
                1 -> bits[y, 319 - x]
                2 -> bits[319 - x, 319 - y]
                3 -> bits[319 - y, x]
                else -> bits[x, y]
            }
            frame[(y + 80) * 640 + x + 160] = if (black) 16 else 235.toByte()
        }
        return frame
    }

    @Test fun autoScanReadsEitherOrientationAndWipesTheWholePreview() = runBlocking {
        for (rotation in 0..3) {
            val frame = preview(b.qr, rotation)
            val read = decodeContactPreview(frame, 640, 480)
            assertTrue(frame.all { it == 0.toByte() })
            assertEquals(b.qr, read)
            assertEquals(ContactCodeResult.Match, a.check(read, a))
            assertEquals(ContactCodeResult.Own, b.check(read, b))
            assertEquals(ContactCodeResult.Stale, a.check(read, null))
            val changed = MessengerContactCode.from(alice, key(2), bob, key(1))
            assertEquals(ContactCodeResult.Stale, a.check(read, changed))
        }
    }

    @Test fun autoScanRejectsOtherAccountsAndIgnoresLinksAndUnrelatedCodes() = runBlocking {
        val other = MessengerContactCode.from("@else:example.test", key(1), alice, key(0))
        val third = decodeContactPreview(preview(other.qr), 640, 480)
        assertEquals(ContactCodeResult.Mismatch, a.check(third, a))
        for (unrelated in listOf("https://example.test", b.qr.lowercase(), b.qr + " ",
            "VELLIVEX:CONTACT:1/2/" + b.digits, b.qr.dropLast(1) + "Z")) {
            val frame = preview(unrelated)
            assertNull(decodeContactPreview(frame, 640, 480))
            assertTrue(frame.all { it == 0.toByte() })
        }
    }

    @Test fun autoScanDiscardsMalformedAndCancelledFrames() = runBlocking {
        for (width in listOf(0, 640, Int.MAX_VALUE)) {
            val truncated = ByteArray(320) { 127 }
            assertNull(decodeContactPreview(truncated, width, 480))
            assertTrue(truncated.all { it == 0.toByte() })
        }
        val blank = ByteArray(640 * 480) { 90 }
        assertNull(decodeContactPreview(blank, 640, 480))
        assertTrue(blank.all { it == 0.toByte() })
        val frame = preview(b.qr)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            decodeContactPreview(frame, 640, 480)
            fail("A cancelled camera session returned a code")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(frame.all { it == 0.toByte() })
    }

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

    @Test fun aPendingCallCannotBeAnsweredAfterTheContactOrAccountChanges() {
        val room = MessengerRoom("!test:example.test", "Test", bob, MessengerMembership.Joined,
            encrypted = true, peerVerified = true)
        val invite = newMessengerCallInvite(room.id, bob, alice, video = true)
        val state = MessengerState(userId = alice, recovery = MessengerRecovery.Ready,
            connection = MessengerConnection.Synced, rooms = listOf(room))
        fun answer(snapshot: MessengerRoom) = state.copy(rooms = listOf(snapshot)).permitsIncomingAnswer(invite)
        assertTrue(answer(room))
        assertFalse(state.copy(userId = bob).permitsIncomingAnswer(invite))
        assertFalse(state.copy(recovery = MessengerRecovery.Checking).permitsIncomingAnswer(invite))
        assertFalse(state.copy(rooms = emptyList()).permitsIncomingAnswer(invite))
        for (problem in ContactComparison.entries)
            assertEquals(!problem.requiresCheck, answer(room.copy(contactComparison = problem)))
        assertFalse(answer(room.copy(id = "!different:example.test")))
        assertFalse(answer(room.copy(peerId = "@different:example.test")))
        assertFalse(answer(room.copy(encrypted = false)))
        assertFalse(answer(room.copy(contactKeyChanged = true)))
        assertFalse(answer(room.copy(peerVerified = false)))
        assertFalse(answer(room.copy(membership = MessengerMembership.Invited)))
        assertFalse(answer(room.copy(selfNotes = true)))
        assertFalse(answer(room.copy(isGroup = true)))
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

    @Test fun confirmedWarningsSurviveAKeyReturningAndRequireFreshExplicitComparison() {
        val legacy = JSONObject().put(bob, a.digits).toString().encodeToByteArray()
        val original = ComparedContactCodes.decode(legacy)
        val replacement = MessengerContactCode.from(alice, key(0), bob, key(3))
        val third = "@other:example.test"
        val other = MessengerContactCode.from(alice, key(0), third, key(4))
        for (problem in listOf(ContactComparison.Changed, ContactComparison.Disagreement)) {
            val warned = original.flag(bob, problem)
            assertSame(warned, warned.flag(bob, problem))
            assertSame(warned, warned.flag(third, problem))
            assertFalse(third in warned)
            assertFalse(original.sameRecords(warned))
            val restored = ComparedContactCodes.decode(warned.remember(third, other, other).encode())
            assertEquals(problem, restored.compare(bob, a))
            assertEquals(problem, restored.compare(bob, a, ContactComparison.Unavailable))
            assertEquals(problem, restored.compare(bob, null))
            assertEquals(ContactComparison.Same, restored.compare(third, other))
            assertEquals(ContactComparison.Changed, restored.compare(bob, replacement))
            assertTrue(runCatching { restored.remember(bob, a, replacement) }.isFailure)
            assertTrue(runCatching { restored.remember(bob, a, b) }.isFailure)
            val accepted = restored.remember(bob, a, a)
            assertEquals(ContactComparison.Same, ComparedContactCodes.decode(accepted.encode()).compare(bob, a))
            val newCode = restored.remember(bob, replacement, replacement)
            assertEquals(ContactComparison.Same, newCode.compare(bob, replacement))
            assertEquals(ContactComparison.Changed, newCode.compare(bob, a))
            assertEquals(a.digits, JSONObject(accepted.encode().decodeToString()).get(bob))
        }
    }

    @Test fun offlineFailuresAreTransientAndInvalidWarningRecordsFailClosed() {
        val original = ComparedContactCodes().remember(bob, a, a)
        assertEquals(ContactComparison.Unavailable, original.compare(bob, a, ContactComparison.Unavailable))
        assertEquals(ContactComparison.Same, ComparedContactCodes.decode(original.encode()).compare(bob, a))
        for (problem in listOf(ContactComparison.Same, ContactComparison.None, ContactComparison.Unavailable)) {
            assertTrue(runCatching { original.flag(bob, problem) }.isFailure)
        }
        fun record() = JSONObject().put("digest", a.digits).put("warning", "Disagreement")
        for (entry in listOf(record().put("digest", "short"), record().put("warning", "Same"),
            record().put("warning", "Unavailable"), record().put("other", 0), record().put("warning", 1),
            record().apply { remove("warning") }, record().apply { remove("digest") })) {
            assertTrue(runCatching {
                ComparedContactCodes.decode(JSONObject().put(bob, entry).toString().encodeToByteArray())
            }.isFailure)
        }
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
