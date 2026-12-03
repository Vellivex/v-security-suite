package com.vellivex.messenger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/** Holds a verified incoming invitation in memory only while the original call is still open. */
internal class MessengerIncomingCalls(
    private val scope: CoroutineScope,
    private val isRinging: suspend (MessengerCallInvite) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val visible = MutableStateFlow<MessengerCallInvite?>(null)
    val incoming = visible.asStateFlow()
    private val seenUntil = linkedMapOf<String, Long>()
    private var candidate: MessengerCallInvite? = null
    private var watcher: Job? = null

    @Synchronized
    fun offer(invite: MessengerCallInvite) {
        val time = now()
        seenUntil.entries.removeAll { it.value <= time }
        if (!invite.isCurrent(invite.roomId, invite.caller, invite.callee, time) || invite.callId in seenUntil) return
        if (seenUntil.size >= 256) return
        seenUntil[invite.callId] = invite.expiresAt
        if (candidate != null) return
        candidate = invite
        watcher = scope.launch {
            try {
                coroutineScope {
                    // A stalled relay request must not leave the phone ringing after expiry.
                    val expiry = launch {
                        delay((invite.expiresAt - now()).coerceAtLeast(0))
                        expire(invite)
                    }
                    try {
                        while (isActive && now() < invite.expiresAt) {
                            try {
                                if (!isRinging(invite)) break
                                synchronized(this@MessengerIncomingCalls) {
                                    if (candidate === invite && now() < invite.expiresAt) visible.value = invite
                                }
                            } catch (_: IOException) {
                                // Retry transient network failures until the original invitation expires.
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                break
                            }
                            delay(2_000)
                        }
                    } finally { expiry.cancel() }
                }
            } finally { expire(invite) }
        }
    }

    @Synchronized
    fun take(callId: String): MessengerCallInvite? {
        val invite = visible.value?.takeIf { it.callId == callId } ?: return null
        expire(invite)
        return invite.takeIf { it.expiresAt > now() }
    }

    @Synchronized
    fun retainOnly(rooms: List<MessengerRoom>) {
        val invite = candidate ?: return
        if (rooms.none { it.id == invite.roomId && it.peerId == invite.caller && !it.isGroup &&
                it.membership == MessengerMembership.Joined && it.encrypted && it.peerVerified }) expire(invite)
    }

    @Synchronized
    fun reset() {
        candidate?.let(::expire)
        seenUntil.clear()
    }

    @Synchronized
    private fun expire(invite: MessengerCallInvite) {
        if (candidate !== invite) return
        candidate = null
        visible.value = null
        watcher?.cancel()
        watcher = null
    }
}
