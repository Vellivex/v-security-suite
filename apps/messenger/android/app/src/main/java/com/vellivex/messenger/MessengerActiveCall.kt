package com.vellivex.messenger

import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

// Never cancel a receive at the deadline. A late reply must remain queued for
// the next loop, even if it arrives at the same time as the timeout.
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun awaitCallDescription(outgoing: ReceiveChannel<String>, timeoutMs: Long = 1_200L): String? =
    select {
        outgoing.onReceiveCatching { it.getOrNull() }
        onTimeout(timeoutMs) { null }
    }

// Only the user gesture, microphone permission and verified conversation can create a session.
// The service holds the foreground grant, while this application-scoped owner keeps the same
// renderer, cipher and relay cursor across Home, App Lock and activity recreation.
internal class MessengerActiveCalls(private val app: MessengerApplication) {
    val recents = MessengerCallRecents()
    var current by mutableStateOf<MessengerActiveCall?>(null)
        private set
    var result by mutableStateOf<String?>(null)
    var groupCallActive by mutableStateOf(false)
        private set

    @MainThread fun claimGroupCall(): Boolean {
        if (current != null || groupCallActive || app.emergency.phase().blocksMessenger) return false
        groupCallActive = true
        return true
    }

    @MainThread fun releaseGroupCall() { groupCallActive = false }

    @MainThread fun start(request: AcceptedCall, self: String) {
        val invite = request.invite
        if (current != null || groupCallActive || app.emergency.phase().blocksMessenger ||
            app.repository.state.value.userId != self || self !in listOf(invite.caller, invite.callee) ||
            !invite.isCurrent(invite.roomId, invite.caller, invite.callee) || !callScreenUnlocked(app) ||
            (request.withoutCamera && invite.callee != self) ||
            request.permissions().any { ContextCompat.checkSelfPermission(app, it) != PackageManager.PERMISSION_GRANTED }) return
        val call = MessengerActiveCall(app, invite, self, request.allowStun && !app.alertPreferences.relayOnly,
            request.withoutCamera, ::finished)
        result = null
        current = call
        try {
            ContextCompat.startForegroundService(app, MessengerActiveCallService.startIntent(app, call.ticket))
        } catch (_: RuntimeException) {
            call.serviceFailed()
        }
    }

    @MainThread fun leaveScreen() { current?.leaveScreen() }
    @MainThread fun end() { current?.end() }

    private fun finished(call: MessengerActiveCall, message: String) {
        if (current !== call) return
        current = null
        result = message
        app.stopService(Intent(app, MessengerActiveCallService::class.java))
    }
}

internal class MessengerActiveCall(private val app: MessengerApplication, val invite: MessengerCallInvite,
    val self: String, internal val allowStun: Boolean, val withoutCamera: Boolean,
    private val finished: (MessengerActiveCall, String) -> Unit) {
    val ticket = UUID.randomUUID().toString()
    val relayOnly = app.alertPreferences.relayOnly
    private val caller = invite.caller == self
    val peer = if (caller) invite.callee else invite.caller
    private val repository get() = app.repository
    private val relay = MessengerCallRelay(app, self)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var stage by mutableStateOf(if (caller) "Opening call…" else "Answering…")
        private set
    val output = CallAudioSelection()
    var connectedAt by mutableStateOf<Long?>(null)
        private set
    var connected by mutableStateOf(false)
        private set
    var muted by mutableStateOf(false)
        private set
    var camera by mutableStateOf(invite.video && !withoutCamera)
        private set
    var cameraMessage by mutableStateOf<String?>(null)
        private set
    private val continuity = MessengerCallContinuity()
    private var completed = false
    private var begun = false
    private var relayStarted = !caller
    private var networkMonitor: ConnectivityManager.NetworkCallback? = null
    private var recovery: Job? = null
    private var onMuted: ((Boolean) -> Unit)? = null
    val browser = MessengerCallWebView(invite.video, status@ { value ->
        val now = SystemClock.elapsedRealtime()
        if (continuity.mediaTimeLeft(now) == 0L) {
            finish("Call disconnected. Check your connection and try again.")
            return@status
        }
        connected = value == "connected"
        continuity.mediaChanged(connected, now)
        if (connected) {
            recovery?.cancel()
            recovery = null
        } else if (continuity.established && recovery == null) {
            // A stalled server poll or a sleeping WebView cannot keep an
            // interrupted microphone alive past the first recovery deadline.
            recovery = scope.launch {
                while (!completed) {
                    val left = continuity.mediaTimeLeft(SystemClock.elapsedRealtime()) ?: break
                    if (left == 0L) {
                        finish("Call disconnected. Check your connection and try again.")
                        break
                    }
                    delay(left)
                }
            }
        }
        if (connected && connectedAt == null) {
            connectedAt = now
            app.calls.recents.connected(self, invite.roomId)
            observeNetwork()
            onMuted?.invoke(muted)
        }
        stage = when (value) {
            "connected" -> "Connected"
            "reconnecting" -> "Reconnecting…"
            else -> "Connecting…"
        }
    }, { reason ->
        finish(when {
            (reason == "route" || reason == "network") && relayOnly ->
                "Couldn’t connect through the relay. Direct calling stayed disabled."
            reason == "network" -> "No usable media address. Check network access for Messenger and try again."
            reason == "negotiation" -> "The phones couldn’t agree on a call connection. Check both have the latest update."
            reason == "route" -> routeFailure()
            else -> "Couldn’t start the call. Check microphone, camera and Android System WebView access."
        })
    }, audioOnly = withoutCamera, onCameraUnavailable = {
        camera = false
        cameraMessage = "Camera unavailable. Tap Camera on to try again."
    })

    @MainThread private fun observeNetwork() {
        if (completed || networkMonitor != null) return
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        val changes = CallNetworkChanges<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (networkMonitor !== this || completed || !changes.available(network)) return
                continuity.networkChanged(SystemClock.elapsedRealtime())
                // A hint only. Do not bind sockets, expose the network handle to
                // the renderer, or change this call's relay and consent policy.
                browser.networkChanged()
            }

            override fun onLost(network: Network) {
                if (networkMonitor !== this || completed || !changes.lost(network)) return
                continuity.networkChanged(SystemClock.elapsedRealtime())
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            networkMonitor = callback
        } catch (_: RuntimeException) {
            // WebRTC observes its own connection states even without Android hints.
        }
    }

    private fun routeFailure(): String = if (allowStun)
        "No media connection. Check network help on both phones. Some Wi-Fi networks isolate devices and need a working relay."
    else "No direct connection. Check for guest Wi-Fi or try Help connect across networks in Calls on both phones."

    @MainThread fun serviceStarted(microphoneStatus: (Boolean) -> Unit) {
        if (completed || begun) return
        begun = true
        onMuted = microphoneStatus
        scope.launch {
            val accountReady = repository.state.map { state ->
                state.userId == self && state.recovery == MessengerRecovery.Ready && state.rooms.any {
                    it.permitsVerifiedDirectCall(invite.roomId, peer)
                }
            }.distinctUntilChanged()
            combine(accountReady, MessengerErasure.revision) { ready, _ ->
                ready && !app.emergency.phase().blocksMessenger
            }.collect { permitted -> if (!permitted) end() }
        }
        scope.launch {
            repository.incomingCall.collect { incoming ->
                if (incoming != null && incoming.callId != invite.callId) repository.declineIncomingCall(incoming.callId)
            }
        }
        scope.launch {
            repository.incomingGroupCall.collect { incoming ->
                if (incoming != null) repository.declineGroupCall(incoming.call.id)
            }
        }
        scope.launch { signal() }
    }

    fun serviceFailed() = finish("Android could not keep the call open. Reopen Messenger and try again.")
    fun end() = finish("Call ended.")
    // The ongoing notification is visible on a locked device. Neither a
    // duplicate gesture nor an old PendingIntent can turn the microphone on.
    @MainThread fun muteFromNotification() {
        if (!muted) toggleMute()
    }

    @MainThread fun toggleMute() {
        if (completed || !continuity.established || (muted && (!connected || !callScreenUnlocked(app)))) return
        muted = !muted
        browser.mute(muted)
        onMuted?.invoke(muted)
    }

    fun toggleCamera() {
        if (completed || withoutCamera || !invite.video || !continuity.established || (!camera && (!connected || !callScreenUnlocked(app)))) return
        cameraMessage = null
        camera = !camera
        browser.camera(camera)
    }

    fun switchCamera() {
        if (connected && camera && invite.video && !withoutCamera && !completed) browser.switchCamera()
    }

    fun leaveScreen() {
        // An explicit start or answer already owns this session. Losing the activity
        // revokes video even before the renderer is ready, without renewing any deadline.
        if (!completed && invite.video) {
            camera = false
            browser.camera(false)
        }
    }

    private fun finish(message: String) {
        if (completed) return
        completed = true
        connected = false
        onMuted = null
        networkMonitor?.let { callback ->
            networkMonitor = null
            runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) output.clear(app.getSystemService(android.media.AudioManager::class.java))
        scope.cancel()
        browser.close()
        if (relayStarted) finishRelay(relay, invite.callId)
        finished(this, message)
    }

    private suspend fun signal() {
        val cipher = MessengerCallCipher(invite, self)
        var step = CallStep.VerifyPeer
        // A slow WebView, relay or long poll must not outlive an unanswered invitation.
        val window = MessengerAnswerWindow(invite.expiresAt, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        fun canAnswer() = window.isOpen(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        fun expired() = finish(if (caller) "No answer." else "This call has ended.")
        val expiry = scope.launch {
            delay(window.duration)
            expired()
        }
        try {
            check(invite.isCurrent(invite.roomId, invite.caller, invite.callee) &&
                repository.checkCallPeer(invite.roomId, peer, refreshSavedCode = true))
            step = CallStep.StartMedia
            // The activity may have paused before Compose ever attached the renderer.
            if (!callScreenUnlocked(app)) leaveScreen()
            browser.prepare(app)
            withTimeout(10_000) { browser.ready.await() }
            val mediaRelay = if (allowStun || relayOnly) withContext(Dispatchers.IO) { relay.mediaRelay() } else null
            if (relayOnly && mediaRelay == null) {
                finish("The private relay is unavailable. Direct calling stayed disabled.")
                return
            }
            if (caller) {
                // The relay exists before publishing the invitation; a missing service can't ring a contact.
                if (!canAnswer()) return expired()
                relayStarted = true
                step = CallStep.CreateSession
                withContext(Dispatchers.IO) { relay.create(invite) }
                step = CallStep.Invite
                if (!canAnswer()) return expired()
                check(repository.sendCallInvite(invite.roomId, invite))
                stage = "Waiting for $peer to answer…"
            } else {
                relayStarted = true
            }
            step = CallStep.StartMedia
            if (!canAnswer()) return expired()
            browser.start(caller, allowStun && !relayOnly, mediaRelay, relayOnly)
            if (!caller) {
                val accept = withTimeout(8000) { browser.outgoing.receive() }
                check(JSONObject(accept).getString("type") == "accept")
                step = CallStep.SealSignal
                val sealed = cipher.seal(accept)
                step = CallStep.SendSignal
                if (!canAnswer()) return expired()
                withContext(Dispatchers.IO) { relay.send(invite.callId, sealed) }
                expiry.cancel()
            }
            var after = 0
            val started = SystemClock.elapsedRealtime()
            var nextTrustCheck = started + 12_000
            var answered = !caller
            var waitingForDescription = false
            var queuedDescription: String? = null
            while (!completed) {
                val now = SystemClock.elapsedRealtime()
                if (now - started > 3_600_000L || (!answered && !canAnswer())) {
                    finish(if (answered) "Call ended." else "No answer.")
                    break
                }
                if (continuity.timedOut(started, answered, now)) {
                    finish(when {
                        continuity.established -> "Call disconnected. Check your connection and try again."
                        relayOnly -> "Couldn’t connect through the relay. Direct calling stayed disabled."
                        else -> routeFailure()
                    })
                    break
                }
                if (now >= nextTrustCheck) {
                    step = CallStep.VerifyPeer
                    // An interrupted call may briefly lose sync during handoff.
                    // No further signal leaves before the normal full peer check.
                    // Local trust changes still end the session immediately.
                    val left = continuity.mediaTimeLeft(now)
                    if (left != null && left > 0 && repository.state.value.connection != MessengerConnection.Synced) {
                        withTimeout(left) {
                            repository.state.first { it.connection == MessengerConnection.Synced ||
                                it.connection == MessengerConnection.SignedOut }
                        }
                    }
                    check(repository.checkCallPeer(invite.roomId, peer))
                    nextTrustCheck = now + 12_000
                }
                while (true) {
                    // An accept or offer needs a local SDP reply before the other
                    // phone can advance. Give it a short head start instead of
                    // blocking the ready reply behind a second long poll.
                    val outgoing = queuedDescription?.also { queuedDescription = null } ?: if (waitingForDescription) {
                        waitingForDescription = false
                        awaitCallDescription(browser.outgoing)
                    } else browser.outgoing.tryReceive().getOrNull()
                    if (outgoing == null || completed) break
                    step = CallStep.SealSignal
                    val sealed = cipher.seal(outgoing)
                    step = CallStep.SendSignal
                    withContext(Dispatchers.IO) { relay.send(invite.callId, sealed) }
                }
                step = CallStep.ReadSignals
                val response = try {
                    withContext(Dispatchers.IO) { relay.poll(invite.callId, after) }
                } catch (error: IOException) {
                    val pause = continuity.retryPollAfter(error, SystemClock.elapsedRealtime()) ?: throw error
                    stage = when {
                        connected -> "Reconnecting to call service…"
                        continuity.established -> "Reconnecting…"
                        else -> "Retrying call setup…"
                    }
                    // Return via the normal session and peer checks. Keep the cursor, keys,
                    // relay policy and media state unchanged while the network settles.
                    delay(pause)
                    continue
                }
                continuity.pollSucceeded()
                if (connected) stage = "Connected"
                else if (stage == "Retrying call setup…") stage = if (answered) "Connecting…" else "Waiting for $peer to answer…"
                step = CallStep.OpenSignal
                if (response.getBoolean("ended")) { finish("Call ended."); break }
                val events = response.getJSONArray("events")
                require(events.length() <= 8)
                for (index in 0 until events.length()) {
                    step = CallStep.OpenSignal
                    val event = events.getJSONObject(index)
                    val seq = event.getInt("seq")
                    require(seq == after + 1)
                    val plain = cipher.open(event.getString("data"))
                    step = CallStep.ApplySignal
                    val type = JSONObject(plain).getString("type")
                    require(if (caller) type == "accept" || type == "answer" else type == "offer")
                    if (type == "accept") {
                        if (!canAnswer()) return expired()
                        answered = true
                        expiry.cancel()
                    }
                    browser.receive(plain)
                    waitingForDescription = type == "accept" || type == "offer"
                    after = seq
                }
                // Wake immediately for an ICE restart, including when Android
                // changes its route while the previous connection still looks up.
                if (!waitingForDescription) {
                    queuedDescription = awaitCallDescription(browser.outgoing, if (connected) 3_000L else 700L)
                }
            }
        } catch (error: CancellationException) {
            if (error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            reportCallFailure(step, error)
            finish(step.failureMessage)
        } catch (error: Exception) {
            reportCallFailure(step, error)
            finish(step.failureMessage)
        } finally {
            expiry.cancel()
            cipher.close()
        }
    }
}

private fun finishRelay(relay: MessengerCallRelay, id: String) {
    // Best effort after the UI scope has closed. The server expires abandoned sessions itself.
    CoroutineScope(Dispatchers.IO).launch { runCatching { relay.end(id) } }
}

private enum class CallStep(val failureMessage: String) {
    VerifyPeer("Check that this contact is still verified and both phones are online."),
    StartMedia("Couldn’t start the call. Check microphone, camera and Android System WebView access."),
    CreateSession("Couldn’t open the private call service. Try again in a moment."),
    Invite("Couldn’t send the call invitation. Check your connection and try again."),
    SendSignal("Couldn’t send the call setup to the other phone. Check your connection."),
    ReadSignals("Couldn’t receive the call setup from the private call service. Check your connection."),
    OpenSignal("Couldn’t verify the other phone’s call setup. End the call and try again."),
    SealSignal("Couldn’t prepare a secure call. End the call and try again."),
    ApplySignal("The other phone’s call setup isn’t supported. Check that both phones are up to date."),
}

// Enabled only by a debug instrumentation test. Nothing is written to disk or emitted in a release.
internal object MessengerCallTestDiagnostics {
    @Volatile var observer: ((String) -> Unit)? = null
}

private fun reportCallFailure(step: CallStep, error: Exception) {
    if (!BuildConfig.DEBUG) return
    val observer = MessengerCallTestDiagnostics.observer ?: return
    val location = if (error is MessengerCallRelay.RelayError) {
        "http=${error.status}"
    } else {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.vellivex.messenger.") }
        if (frame != null) "at=${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}" else ""
    }
    observer("step=${step.name} error=${error.javaClass.simpleName} $location".trimEnd())
}
