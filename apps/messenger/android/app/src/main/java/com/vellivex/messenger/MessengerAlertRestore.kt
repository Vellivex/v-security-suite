package com.vellivex.messenger

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class AlertRestoreState { Stop, Ready, Busy, Offline, Try }

/**
 * Restore only the saved session for an already opted-in foreground service. A brief
 * outage of the server itself does not necessarily cause an Android network change.
 * Recheck eligibility after every wait and serialize with the repository's own gate.
 */
internal suspend fun restoreAlertSession(
    state: () -> AlertRestoreState,
    restore: suspend () -> Boolean,
    waitForNetwork: suspend (Long) -> Boolean,
): Boolean {
    val backoff = longArrayOf(5_000L, 20_000L, 60_000L, 120_000L, 300_000L)
    var step = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val wait = when (state()) {
            AlertRestoreState.Stop -> return false
            AlertRestoreState.Ready -> return true
            AlertRestoreState.Offline -> backoff.last()
            AlertRestoreState.Busy -> backoff.first()
            AlertRestoreState.Try -> {
                if (restore()) return true
                backoff[step].also { step = (step + 1).coerceAtMost(backoff.lastIndex) }
            }
        }
        // A usable new network can wake a long wait early. Each retry still checks
        // the actual active network and the opt-in, even if a stale event was queued.
        if (waitForNetwork(wait)) step = 0
    }
}

// The room snapshot has already passed the account block-list filter. Recheck it
// for each roster or trust change, even when the incoming invitation is unchanged.
internal fun MessengerState.allowsRinging(invite: MessengerCallInvite, now: Long): Boolean {
    val self = userId ?: return false
    return recovery == MessengerRecovery.Ready &&
        invite.isCurrent(invite.roomId, invite.caller, self, now) && rooms.any {
            it.id == invite.roomId && it.peerId == invite.caller && !it.isGroup &&
                it.membership == MessengerMembership.Joined && it.encrypted && it.peerVerified &&
                !it.contactComparison.requiresCheck
        }
}

internal fun MessengerState.allowsRinging(event: MessengerGroupCallEvent, now: Long): Boolean {
    val self = userId ?: return false
    val call = event.call
    return recovery == MessengerRecovery.Ready && event.isInvitation && event.sender == call.caller &&
        event.sender != self && call.current(now) && call.members.any { it.userId == self } &&
        call.members.any { it.userId == event.sender } && rooms.any(call.binding::matches)
}
