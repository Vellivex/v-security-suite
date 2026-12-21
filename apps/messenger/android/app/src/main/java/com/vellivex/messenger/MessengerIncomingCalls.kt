package com.vellivex.messenger

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Attempt(val invite: MessengerCallInvite, wall: Long, val start: Long) {
        val window = MessengerAnswerWindow(invite.expiresAt, wall, start)
    }

    private val visible = MutableStateFlow<MessengerCallInvite?>(null)
    val incoming = visible.asStateFlow()
    private val seenUntil = linkedMapOf<String, Long>()
    private var candidate: Attempt? = null
    private var redial: Attempt? = null
    private var watcher: Job? = null

    @Synchronized
    fun offer(invite: MessengerCallInvite) {
        val time = now()
        seenUntil.entries.removeAll { it.value <= time }
        if (!invite.isCurrent(invite.roomId, invite.caller, invite.callee, time) || invite.callId in seenUntil) return
        if (seenUntil.size >= 256) return
        seenUntil[invite.callId] = invite.expiresAt
        val active = candidate?.invite
        if (active != null) {
            // A hang-up and a quick redial can arrive between two relay checks.
            // Keep only the newest retry for this verified pair. It has its own
            // ticket, deadline and server check, and cannot inherit an Answer.
            if (invite.roomId == active.roomId && invite.caller == active.caller && invite.callee == active.callee &&
                invite.expiresAt >= (redial?.invite?.expiresAt ?: active.expiresAt)) {
                redial = Attempt(invite, time, elapsed())
            }
            return
        }
        watch(Attempt(invite, time, elapsed()))
    }

    private fun watch(attempt: Attempt) {
        val invite = attempt.invite
        if (!attempt.window.isOpen(now(), elapsed())) return
        candidate = attempt
        // Publish the handle before a synchronous relay response can close it.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var ended = false
            try {
                coroutineScope {
                    // Count time already spent waiting behind an earlier invitation.
                    val expiry = launch {
                        val left = attempt.window.duration - (elapsed() - attempt.start)
                        delay(minOf(left, invite.expiresAt - now()).coerceAtLeast(0))
                        expire(attempt, checkRedial = true)
                    }
                    try {
                        while (isActive && attempt.window.isOpen(now(), elapsed())) {
                            try {
                                if (!isRinging(invite)) {
                                    ended = true
                                    break
                                }
                                synchronized(this@MessengerIncomingCalls) {
                                    if (candidate === attempt && attempt.window.isOpen(now(), elapsed())) visible.value = invite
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
            } finally {
                expire(attempt, checkRedial = isActive && (ended || !attempt.window.isOpen(now(), elapsed())))
            }
        }
        watcher = job
        job.start()
    }

    @Synchronized
    fun take(callId: String): MessengerCallInvite? {
        val attempt = candidate ?: return null
        val invite = visible.value?.takeIf { it === attempt.invite && it.callId == callId } ?: return null
        expire(attempt)
        return invite.takeIf { attempt.window.isOpen(now(), elapsed()) }
    }

    @Synchronized
    fun retainOnly(rooms: List<MessengerRoom>) {
        val attempt = candidate ?: return
        val invite = attempt.invite
        if (rooms.none { it.permitsVerifiedDirectCall(invite.roomId, invite.caller) }) expire(attempt)
    }

    @Synchronized
    fun reset() {
        candidate?.let { expire(it) }
        seenUntil.clear()
    }

    @Synchronized
    private fun expire(attempt: Attempt, checkRedial: Boolean = false) {
        if (candidate !== attempt) return
        val pending = redial
        redial = null
        candidate = null
        visible.value = null
        watcher?.cancel()
        watcher = null
        if (checkRedial && pending != null && scope.isActive) watch(pending)
    }
}
