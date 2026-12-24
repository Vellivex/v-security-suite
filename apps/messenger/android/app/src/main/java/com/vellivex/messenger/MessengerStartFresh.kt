package com.vellivex.messenger

internal const val PROFILE_REPLACEMENT = "replace-v1"

internal enum class FreshProfileChoice { KeepEmail, NewEmail }

/** An ordinary closure can never replace a profile in place or transfer a subscription. */
internal fun requireFreshClosure(choice: FreshProfileChoice?, owner: String, state: MessengerState,
    inCall: Boolean, active: Boolean, lockEnabled: Boolean, phase: ErasurePhase,
    allowReplacement: Boolean = false) {
    if (choice == null || (choice == FreshProfileChoice.KeepEmail && !allowReplacement))
        throw MessengerFailure("Keeping this email is unavailable.")
    if (choice == FreshProfileChoice.KeepEmail && phase != ErasurePhase.Off)
        throw MessengerFailure("Finish or turn off emergency deletion before replacing your profile.")
    if (!active) throw MessengerFailure("Refresh Hardened access before starting over.")
    if (!lockEnabled) throw MessengerFailure("Set up a regular PIN under Profile → App Lock first.")
    if (inCall) throw MessengerFailure("Finish your call first.")
    if (owner.isBlank() || state.userId != owner || state.busy || state.verification != null ||
        state.connection != MessengerConnection.Synced || state.recovery != MessengerRecovery.Ready ||
        phase !in setOf(ErasurePhase.Off, ErasurePhase.Armed)) {
        throw MessengerFailure("Finish account setup, recovery or verification and wait for sync before starting over.")
    }
}

/** The PIN never leaves the device. Only a separately confirmed closure can reach the erasure service. */
internal fun confirmFreshClosure(choice: FreshProfileChoice?, owner: String, challenge: String,
    code: String, pin: String, reviewed: Boolean, consent: Boolean, checkReady: () -> Unit,
    draft: () -> ErasureTicket?, verifyRegularPin: (String) -> Boolean, reconcile: () -> Boolean,
    allowReplacement: Boolean = false, confirm: (String, String, String) -> Unit) {
    val replacement = choice == FreshProfileChoice.KeepEmail
    if (choice == null || (replacement && !allowReplacement) || !reviewed || !consent || owner.isBlank() ||
        challenge.isBlank() || !code.matches(Regex("[0-9]{8}")) || !pin.matches(Regex("[0-9]{6}")))
        throw MessengerFailure("Review the consequences and enter the email code and regular PIN.")
    checkReady()
    val saved = draft()
    if (saved == null || saved.userId != owner || saved.phase != ErasurePhase.Preparing ||
        saved.action != (if (replacement) PROFILE_REPLACEMENT else "close") || saved.challenge != challenge)
        throw MessengerFailure("Your request changed. Reopen Start fresh.")
    if (!verifyRegularPin(pin)) throw MessengerFailure("Check your regular App Lock PIN and try again.")
    // A dropped response must be reconciled before retrying the very same receipt.
    if (saved.submitted && reconcile()) return
    checkReady()
    if (draft() != saved) throw MessengerFailure("Your request changed. Reopen Start fresh.")
    confirm(owner, challenge, code)
}
