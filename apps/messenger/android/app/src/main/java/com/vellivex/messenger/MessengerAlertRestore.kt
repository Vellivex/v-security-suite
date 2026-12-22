package com.vellivex.messenger

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rustcomponents.sdk.SyncServiceState

internal enum class AlertRestoreState { Stop, Ready, Busy, Offline, Try, Restart }
internal enum class AlertSyncHealth { Managed, Stopped, AuthRejected }

internal fun SyncServiceState.alertHealth(authRejected: Boolean) = when {
    authRejected -> AlertSyncHealth.AuthRejected
    this == SyncServiceState.ERROR || this == SyncServiceState.TERMINATED -> AlertSyncHealth.Stopped
    // The SDK owns its ordinary offline retry. IDLE can also be an intentional stop.
    else -> AlertSyncHealth.Managed
}

private val alertRetryWaits = longArrayOf(5_000L, 20_000L, 60_000L, 120_000L, 300_000L)

// A screen or session update can arrive immediately after Android restores network
// access. Conflate wakeups, but keep the return of connectivity until it is observed.
internal class AlertRestoreWakeups {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val network = AtomicBoolean(false)

    fun check() { changes.trySend(Unit) }
    fun networkReturned() { network.set(true); check() }
    fun close() { changes.close() }

    suspend fun waitForChange(timeout: Long?): Boolean {
        if (timeout == null) changes.receive() else withTimeoutOrNull(timeout) { changes.receive() }
        return network.getAndSet(false)
    }
}

/**
 * Restore only a saved session for an opted-in foreground service. Keep watching
 * after it opens. A later recovery check can lose its connection, and a stopped
 * sync task can also leave an otherwise usable account open.
 *
 * A null timeout waits for a signal without polling. True means a usable network
 * returned. A change of session state must never shorten the restart backoff.
 */
internal suspend fun maintainAlertSession(
    state: () -> AlertRestoreState,
    restore: suspend () -> Boolean,
    restart: suspend () -> Unit,
    elapsed: () -> Long,
    waitForChange: suspend (Long?) -> Boolean,
) {
    var restoreStep = 0
    var restoreAt = 0L
    var earliestRestore = 0L
    var restartStep = 0
    var restartAt = 0L
    val last = alertRetryWaits.lastIndex
    while (true) {
        currentCoroutineContext().ensureActive()
        val now = elapsed()
        val wait = when (state()) {
            AlertRestoreState.Stop -> return
            AlertRestoreState.Ready -> {
                restoreStep = 0
                restoreAt = 0L
                earliestRestore = 0L
                null
            }
            AlertRestoreState.Offline -> alertRetryWaits.last()
            AlertRestoreState.Busy -> alertRetryWaits.first()
            AlertRestoreState.Try -> {
                if (now >= restoreAt) {
                    val restored = restore()
                    val finished = elapsed()
                    earliestRestore = finished + alertRetryWaits.first()
                    restoreAt = if (restored) earliestRestore else finished + alertRetryWaits[restoreStep]
                    if (!restored) restoreStep = (restoreStep + 1).coerceAtMost(last)
                    continue // Re-read eligibility, including any concurrent foreground restore.
                }
                restoreAt - now
            }
            AlertRestoreState.Restart -> {
                // Give late authentication and offline callbacks time to arrive.
                // A short RUNNING pulse followed by ERROR must not reset this budget.
                if (restartAt == 0L || now - restartAt > alertRetryWaits.last()) {
                    restartStep = 0
                    restartAt = now + alertRetryWaits.first()
                }
                if (now >= restartAt) {
                    restart()
                    restartStep = (restartStep + 1).coerceAtMost(last)
                    restartAt = elapsed() + alertRetryWaits[restartStep]
                    continue
                }
                restartAt - now
            }
        }
        if (waitForChange(wait) && (elapsed() >= earliestRestore || restoreAt > earliestRestore)) {
            // Even an early handover shortens a long outage backoff. Keep the original
            // five-second floor and ignore a registration callback during the first retry.
            restoreStep = 0
            restoreAt = earliestRestore
        }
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
