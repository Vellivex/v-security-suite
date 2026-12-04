package com.vellivex.messenger

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class EmergencySetupState(val phase: ErasurePhase, val challenge: String? = null, val disabling: Boolean = false, val hardenedUntil: Long? = null)

internal class EmergencyAccountSettings(private val application: MessengerApplication, private val userId: String) {
    private val coordinator get() = application.emergency
    private val lock get() = coordinator.lock
    private val ticket get() = coordinator.ticket

    suspend fun snapshot(): EmergencySetupState = withContext(Dispatchers.IO) {
        val phase = coordinator.phase()
        val expiry = ticket.hardenedUntil(userId)
        if (phase != ErasurePhase.Preparing && phase != ErasurePhase.Armed) return@withContext EmergencySetupState(phase, hardenedUntil = expiry)
        try {
            val revoke = ticket.pendingChallenge("revoke")
            EmergencySetupState(phase, revoke ?: ticket.pendingChallenge("enroll"), revoke != null, expiry)
        } catch (_: MessengerFailure) {
            EmergencySetupState(ErasurePhase.Unavailable)
        }
    }

    private suspend fun <T> manage(pin: String?, requiresHardened: Boolean = false, operation: () -> T): T = withContext(Dispatchers.IO) {
        coordinator.operationMutex.withLock {
            val account = application.repository.state.value
            if (account.userId != userId || account.recovery != MessengerRecovery.Ready || !lock.enabled || coordinator.phase().blocksMessenger) {
                throw MessengerFailure("Open the secured profile for this account to manage emergency deletion.")
            }
            if (requiresHardened && ticket.hardenedUntil(userId) == null) {
                throw MessengerFailure("Check Hardened access in Messenger to set up an emergency PIN.")
            }
            if (pin != null && !lock.verify(pin)) throw MessengerFailure("Could not confirm the ordinary Messenger PIN.")
            operation()
        }
    }

    suspend fun requestCode(email: String, pin: String, disable: Boolean): String = manage(pin, requiresHardened = !disable) {
        if (!ticket.capabilityAvailable()) throw MessengerFailure("The account deletion service is unavailable. Connect to the internet and try again.")
        if (disable) ticket.beginRevocation(email) else {
            if (ticket.phase() == ErasurePhase.Armed) throw MessengerFailure("Turn off the existing registration with email verification, then set it up again.")
            ticket.beginEnrollment(email)
        }
    }

    suspend fun arm(challenge: String, code: String, pin: String, newPin: String, confirmation: String) = manage(pin, requiresHardened = true) {
        if (ticket.phase() != ErasurePhase.Preparing || ticket.pendingChallenge("enroll") != challenge) {
            throw MessengerFailure("Request a new email code to finish setup.")
        }
        // A staged local verifier cannot trigger deletion until the account service accepts the OTP
        // and the matching ticket is durably marked Armed. A lost response can be reconciled.
        if (!lock.setEmergencyPin(pin, newPin, confirmation)) throw MessengerFailure("Could not save that emergency PIN. Choose six matching digits different from your ordinary PIN.")
        ticket.finishEnrollment(challenge, code)
    }

    suspend fun disarm(challenge: String, code: String, pin: String) = manage(pin) {
        ticket.finishRevocation(challenge, code)
        clearDisarmedPin(pin)
    }

    suspend fun cancelSetup(pin: String) = manage(pin) {
        ticket.cancelEnrollment()
        clearDisarmedPin(pin)
    }

    private fun clearDisarmedPin(pin: String) {
        if (ticket.phase() != ErasurePhase.Off || (lock.emergencyEnabled && !lock.removeEmergencyPin(pin))) {
            throw MessengerFailure("The local setup needs another check. Reopen Emergency deletion and cancel the unfinished setup.")
        }
    }

    suspend fun refresh() = manage(null) { ticket.reconcileEnrollment(); Unit }
}

@Composable
internal fun emergencySettingsActions(application: MessengerApplication, userId: String): MessengerEmergencySettingsActions {
    val settings = remember(application, userId) { EmergencyAccountSettings(application, userId) }
    val durableRevision by MessengerErasure.revision.collectAsStateWithLifecycle()
    var localRevision by remember(settings) { mutableIntStateOf(0) }
    var state by remember(settings) { mutableStateOf(EmergencySetupState(ErasurePhase.Unavailable)) }
    LaunchedEffect(settings, durableRevision, localRevision) {
        do {
            state = settings.snapshot()
            val expiry = state.hardenedUntil ?: break
            delay((expiry * 1000 - System.currentTimeMillis()).coerceIn(1L, 60_000L))
        } while (true)
    }
    return MessengerEmergencySettingsActions(state.phase, state.challenge, state.disabling, canEnroll = state.hardenedUntil != null,
        requestCode = settings::requestCode,
        arm = { challenge, code, pin, emergency, confirmation ->
            try { settings.arm(challenge, code, pin, emergency, confirmation) } finally { localRevision++ }
        },
        disarm = { challenge, code, pin ->
            try { settings.disarm(challenge, code, pin) } finally { localRevision++ }
        },
        refresh = { try { settings.refresh() } finally { localRevision++ } },
        cancelSetup = { pin -> try { settings.cancelSetup(pin) } finally { localRevision++ } },
    )
}
