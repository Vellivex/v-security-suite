package com.vellivex.messenger

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Keeps one original, verified group invitation until it expires, is handled, or its roster changes. */
internal class MessengerIncomingGroupCalls(private val scope: CoroutineScope,
    private val transport: (MessengerGroupCallEvent) -> MessengerGroupCallTransport?) {
    private val visible = MutableStateFlow<MessengerGroupCallEvent?>(null)
    val incoming = visible.asStateFlow()
    private val seen = linkedMapOf<String, Long>()
    private var candidate: MessengerGroupCallEvent? = null
    private var watcher: Job? = null

    @Synchronized fun offer(event: MessengerGroupCallEvent) {
        val now = System.currentTimeMillis()
        seen.entries.removeAll { it.value <= now }
        if (!event.isInvitation || !event.call.current(now) || event.call.id in seen || seen.size >= 256) return
        seen[event.call.id] = event.call.expiresAt
        if (candidate != null) return
        candidate = event
        watcher = scope.launch {
            try {
                val relay = transport(event) ?: return@launch
                coroutineScope {
                    val expiry = launch {
                        delay((event.call.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
                        remove(event)
                    }
                    try {
                        while (isActive && event.call.current()) {
                            try {
                                if (!relay.invitationOpen(event.call)) break
                                synchronized(this@MessengerIncomingGroupCalls) {
                                    if (candidate === event && event.call.current()) visible.value = event
                                }
                            } catch (_: IOException) {
                                // A transient outage can recover within the invitation's original lifetime.
                            }
                            delay(3_000)
                        }
                    } finally { expiry.cancel() }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Malformed or unsupported relay responses do not produce a ringing invitation.
            } finally { remove(event) }
        }
    }

    @Synchronized fun take(id: String): MessengerGroupCallEvent? {
        val event = visible.value?.takeIf { it.call.id == id } ?: return null
        remove(event)
        return event.takeIf { it.call.current() }
    }

    @Synchronized fun retainOnly(rooms: List<MessengerRoom>) {
        val event = candidate ?: return
        if (rooms.none(event.call.binding::matches)) remove(event)
    }

    @Synchronized fun reset() {
        candidate?.let(::remove)
        seen.clear()
    }

    @Synchronized private fun remove(event: MessengerGroupCallEvent) {
        if (candidate !== event) return
        candidate = null
        visible.value = null
        watcher?.cancel()
        watcher = null
    }
}
