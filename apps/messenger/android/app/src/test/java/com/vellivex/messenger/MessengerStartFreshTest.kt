package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerStartFreshTest {
    private val owner = "@owner:example.test"
    private val ready = MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced)
    private val request = ErasureTicket(ErasurePhase.Preparing, userId = owner, action = "close",
        challenge = "challenge", deviceId = "phone")

    @Test fun sessionAndAccessMustBeReadyBeforeAnyRequest() {
        fun check(state: MessengerState = ready, choice: FreshProfileChoice? = FreshProfileChoice.NewEmail,
            inCall: Boolean = false, entitled: Boolean = true, lockEnabled: Boolean = true,
            phase: ErasurePhase = ErasurePhase.Off) =
            requireFreshClosure(choice, owner, state, inCall, entitled, lockEnabled, phase)
        check()
        check(phase = ErasurePhase.Armed)
        for (state in listOf(ready.copy(userId = null), ready.copy(userId = "@other:example.test"),
            ready.copy(recovery = MessengerRecovery.Checking), ready.copy(connection = MessengerConnection.Offline),
            ready.copy(busy = true))) assertThrows(MessengerFailure::class.java) { check(state) }
        assertThrows(MessengerFailure::class.java) { check(choice = null) }
        assertThrows(MessengerFailure::class.java) { check(choice = FreshProfileChoice.KeepEmail) }
        assertThrows(MessengerFailure::class.java) { check(phase = ErasurePhase.LocalPurgeRequired) }
        assertThrows(MessengerFailure::class.java) { check(inCall = true) }
        assertThrows(MessengerFailure::class.java) { check(entitled = false) }
        assertThrows(MessengerFailure::class.java) { check(lockEnabled = false) }
    }

    private class TestClosure(var draft: ErasureTicket?) {
        var verified = 0
        var submitted = 0
        var reconciled = 0
        var checks = 0
        fun run(choice: FreshProfileChoice = FreshProfileChoice.NewEmail, pin: String = "412208",
            code: String = "54182331", reviewed: Boolean = true, consent: Boolean = true,
            checkReady: () -> Unit = {}, afterPin: () -> Unit = {}, acceptedAlready: Boolean = false) {
            confirmFreshClosure(choice, "@owner:example.test", "challenge", code, pin, reviewed, consent,
                { checks++; checkReady() }, { draft }, { verified++; afterPin(); it == "412208" },
                { reconciled++; acceptedAlready }) { account, challenge, value ->
                assertEquals("@owner:example.test", account)
                assertEquals("challenge", challenge)
                assertEquals("54182331", value)
                submitted++
            }
        }
    }

    @Test fun sameEmailOrIncompleteReviewCanNeverCloseAnAccount() {
        val op = TestClosure(request)
        assertThrows(MessengerFailure::class.java) { op.run(choice = FreshProfileChoice.KeepEmail) }
        assertThrows(MessengerFailure::class.java) { op.run(consent = false) }
        assertThrows(MessengerFailure::class.java) { op.run(reviewed = false) }
        assertThrows(MessengerFailure::class.java) { op.run(pin = "abcdef") }
        assertThrows(MessengerFailure::class.java) { op.run(code = "12345") }
        assertEquals(0, op.verified)
        assertEquals(0, op.submitted)
    }

    @Test fun rejectsMissingChangedAndUploadClosureRequests() {
        for (draft in listOf(null, request.copy(userId = "@another:example.test"),
            request.copy(action = "close_with_uploads"), request.copy(challenge = "other"),
            request.copy(phase = ErasurePhase.Completed))) {
            val op = TestClosure(draft)
            assertThrows(MessengerFailure::class.java) { op.run() }
            assertEquals(0, op.verified)
            assertEquals(0, op.submitted)
        }
        val op = TestClosure(request)
        assertThrows(MessengerFailure::class.java) { op.run(afterPin = { op.draft = request.copy(deviceId = "new") }) }
        assertEquals(0, op.submitted)
    }

    @Test fun regularPinAndCurrentSessionAreBothRequiredAtCommit() {
        val op = TestClosure(request)
        assertThrows(MessengerFailure::class.java) { op.run(pin = "111111") }
        assertEquals(1, op.verified)
        assertEquals(0, op.submitted)
        var active = true
        assertThrows(MessengerFailure::class.java) { op.run(checkReady = {
            if (!active) throw MessengerFailure("Session changed")
        }, afterPin = { active = false }) }
        assertEquals(0, op.submitted)
        op.run()
        assertEquals(1, op.submitted)
        assertEquals(0, op.reconciled)
    }

    @Test fun interruptedReceiptIsCheckedBeforeRetry() {
        val op = TestClosure(request.copy(submitted = true))
        op.run(acceptedAlready = true)
        assertEquals(1, op.reconciled)
        assertEquals(0, op.submitted)
        op.run()
        assertEquals(2, op.reconciled)
        assertEquals(1, op.submitted)
    }
}
