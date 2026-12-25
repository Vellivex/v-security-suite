package com.vellivex.messenger

import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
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

// Keep exactly one read for the current cursor. A late local offer or answer
// can leave while it waits. The parent owns peer checks, cipher state and
// ordered writes. Only a read error may consume the poll recovery budget.
internal class CallPollResult<T>(val read: Result<T>, val queued: String?)

internal suspend fun <T> pollWithCallDescriptions(
    outgoing: ReceiveChannel<String>, poll: suspend () -> T,
    verify: suspend (String) -> Unit, send: suspend (String) -> Unit,
): CallPollResult<T> = coroutineScope {
    val read = async(start = CoroutineStart.UNDISPATCHED) {
        try { Result.success(poll()) } catch (failure: IOException) { Result.failure<T>(failure) }
    }
    var queued: String? = null
    while (true) {
        val message = select<String?> {
            // Process an already available end or rejection first, leaving
            // a simultaneously queued description in the channel.
            read.onJoin { null }
            outgoing.onReceive { it }
        } ?: break
        ensureActive()
        verify(message)
        ensureActive()
        if (read.isCompleted) {
            // The read completed during a peer check. Let the caller inspect
            // the response before sealing, without losing FIFO order.
            queued = message
            break
        }
        send(message)
    }
    CallPollResult(read.await(), queued)
}

// Only the user gesture, microphone permission and verified conversation can create a session.
// The service holds the foreground grant, while this application-scoped owner keeps the same
// renderer, cipher and relay cursor across Home, App Lock and activity recreation.
// An in-memory hint for a single Android default network. A hint never supplies
// a relay endpoint or relaxes the call's privacy or peer-verification policy.
internal class RelayRouteMemory<T : Any> {
    private var network: T? = null
    private var since = 0L
    fun clear() { network = null; since = 0L }
    fun heard(start: T?, end: T?, tcp: Boolean, now: Long) {
        clear()
        if (tcp && start != null && start == end && now >= 0L) {
            network = start
            since = now
        }
    }
    fun preferTcp(active: T?, now: Long): Boolean {
        if (active == null || active != network || now < since || now - since >= 600_000L) clear()
        return network != null
    }
}

internal class MessengerActiveCalls(private val app: MessengerApplication) {
    val relayRoutes = RelayRouteMemory<Network>()
    val privacy = DirectCallChoices()
    fun defaultNetwork(): Network? = try {
        app.getSystemService(ConnectivityManager::class.java)?.activeNetwork
    } catch (_: RuntimeException) { null }
    val recents = MessengerCallRecents()
    var current by mutableStateOf<MessengerActiveCall?>(null)
        private set
    var result by mutableStateOf<String?>(null)
    var groupCallActive by mutableStateOf(false)
        private set

    @MainThread fun claimGroupCall(): Boolean {
        if (VGuardMaximum.selected(app)) return false
        if (current != null || groupCallActive || app.screenGuard.blocked || app.emergency.phase().blocksMessenger) return false
        groupCallActive = true
        return true
    }

    @MainThread fun releaseGroupCall() { groupCallActive = false }

    @MainThread fun start(request: AcceptedCall, self: String) {
        val invite = request.invite
        if (current != null || groupCallActive || app.screenGuard.blocked || app.emergency.phase().blocksMessenger ||
            app.repository.state.value.userId != self || self !in listOf(invite.caller, invite.callee) ||
            !invite.isCurrent(invite.roomId, invite.caller, invite.callee) || !callScreenUnlocked(app) ||
            (request.withoutCamera && invite.callee != self) ||
            request.permissions().any { ContextCompat.checkSelfPermission(app, it) != PackageManager.PERMISSION_GRANTED }) return
        val route = request.route.constrain(app.alertPreferences.relayOnly || privacy.requiresRelay(invite))
        val call = MessengerActiveCall(app, invite, self, route,
            request.withoutCamera, request.media, request.mediaBaseline, ::finished)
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

// Shared with the restricted call view. Only fixed strings belong here.
internal enum class DirectCallStage(val title: String, val detail: String? = null, val step: Int = 0) {
    Opening("Opening call…", "Checking the conversation and call service.", 1),
    Waiting("Waiting for an answer…", "Your microphone stays off until they answer.", 1),
    Answering("Answering…", "Checking the conversation and call service.", 1),
    AwaitingOffer("Answering…", "Answer sent. Waiting for the caller’s phone.", 2),
    StartingMedia("Connecting…", "Starting your microphone.", 2),
    Connecting("Connecting…", "Finding a connection between the phones.", 2),
    AwaitingReply("Connecting…", "Waiting for the other phone to respond.", 2),
    CheckingPair("Connecting…", "Testing a network route between the phones.", 2),
    CheckingRelay("Connecting…", "Relay assigned. Testing the connection between the phones.", 2),
    CheckingMixedRelay("Connecting…", "Trying both relay routes. Direct calls stay off.", 2),
    CheckingSecureRelay("Connecting…", "Relay connected. Setting up encrypted audio.", 2),
    RelayBusy("Relay busy", "Wait a moment and try calling again."),
    CheckingLocal("Connecting…", "One phone offered only local network names. Guest Wi-Fi can block this route.", 2),
    CheckingAudio("Connecting…", "Network connected. Waiting for audio from the other phone.", 3),
    CheckingMicrophone("Connecting…", "Microphone input is paused on this phone. Check Android’s mic access.", 3),
    CheckingSender("Connecting…", "This phone hasn’t sent audio yet. Check microphone access.", 3),
    WaitingForPeerAudio("Connecting…", "This phone sent audio. Waiting for audio from the other phone.", 3),
    WaitingForPlayback("Connecting…", "Audio arrived. Waiting for this phone’s audio track to start.", 3),
    CheckingReceiver("Connecting…", "Network connected. This phone is still checking incoming audio.", 3),
    Retrying("Reconnecting…", "Trying the audio connection again.", 2),
    RetryingSetup("Retrying call setup…", "Check that both phones are online.", 2),
    Reconnecting("Reconnecting…", "Give audio up to 25 seconds to return."),
    ServiceInterrupted("Reconnecting to call service…", "Audio can continue while the service reconnects."),
    PlaybackPaused("Audio paused", "Incoming audio is paused on this phone."),
    Connected("Connected"),
}

// Playback state never establishes a call or replaces an interrupted network status.
internal fun directCallDisplayStage(progress: DirectCallStage, retryingService: Boolean, established: Boolean,
    playbackPaused: Boolean): DirectCallStage = when {
    retryingService && progress == DirectCallStage.Connected -> DirectCallStage.ServiceInterrupted
    retryingService && established -> DirectCallStage.Reconnecting
    retryingService -> DirectCallStage.RetryingSetup
    progress == DirectCallStage.Connected && playbackPaused -> DirectCallStage.PlaybackPaused
    else -> progress
}

internal fun callRouteStage(value: String, relayOnly: Boolean): DirectCallStage? = when (value) {
    "audio" -> DirectCallStage.CheckingAudio
    "mic" -> DirectCallStage.CheckingMicrophone
    "nosend" -> DirectCallStage.CheckingSender
    "sent" -> DirectCallStage.WaitingForPeerAudio
    "arrived" -> DirectCallStage.WaitingForPlayback
    "stats" -> DirectCallStage.CheckingReceiver
    "relay" -> if (relayOnly) DirectCallStage.CheckingRelay else null
    "mixed" -> if (relayOnly) DirectCallStage.CheckingMixedRelay else null
    "secure" -> if (relayOnly) DirectCallStage.CheckingSecureRelay else null
    "busy" -> if (relayOnly) DirectCallStage.RelayBusy else null
    "local" -> if (relayOnly) DirectCallStage.CheckingPair else DirectCallStage.CheckingLocal
    "pairing" -> DirectCallStage.CheckingPair
    else -> null
}

internal fun directCallRouteHelp(relayOnly: Boolean, allowStun: Boolean, route: DirectCallStage? = null): String = when {
    route == DirectCallStage.CheckingMicrophone ->
        "Microphone input paused on this phone. Check Android’s mic access and close other recording apps."
    route == DirectCallStage.CheckingSender ->
        "This phone didn’t send audio. Check Messenger’s microphone permission and Android’s mic access."
    route == DirectCallStage.WaitingForPeerAudio ->
        "This phone sent audio but received none. Check the other phone’s microphone and connection."
    route == DirectCallStage.WaitingForPlayback ->
        "Audio reached this phone but its audio track didn’t start. Update Android System WebView and try again."
    route == DirectCallStage.CheckingReceiver ->
        "This phone couldn’t verify incoming audio. Update Android System WebView and try again."
    route == DirectCallStage.CheckingAudio ->
        "The network connected but audio didn’t arrive. Check microphone access on both phones."
    relayOnly && route == DirectCallStage.RelayBusy ->
        "The relay is busy. Wait a moment and try calling again. Direct calling stayed off."
    relayOnly && route == DirectCallStage.CheckingSecureRelay ->
        "The network route opened but encrypted audio setup did not finish. Direct calling stayed off."
    relayOnly && route == DirectCallStage.CheckingMixedRelay ->
        "The phones couldn’t pair through the relay. Try changing one phone’s network. Direct calling stayed off."
    relayOnly && route == DirectCallStage.CheckingRelay ->
        "The relay was assigned but the phones couldn’t connect. Try another network. Direct calling stayed off."
    relayOnly -> "Relay unavailable. Check the relay in Calls and try again. Direct calling stayed off."
    route == DirectCallStage.CheckingLocal ->
        "Local names only on one phone. Try the same non-guest Wi-Fi or Help connect across networks on both phones."
    allowStun -> "Audio didn’t connect. Check Help connect across networks on both phones or change Wi-Fi."
    else -> "No direct audio. Try the same non-guest Wi-Fi or Help connect across networks on both phones."
}

internal class MessengerActiveCall(private val app: MessengerApplication, val invite: MessengerCallInvite,
    val self: String, private val networkRoute: DirectCallRoute, val withoutCamera: Boolean,
    private val reviewedMedia: CallMediaChoice?, private val mediaBaseline: CallMediaChoice?,
    private val finished: (MessengerActiveCall, String) -> Unit) {
    val ticket = UUID.randomUUID().toString()
    val relayOnly = networkRoute.relayOnly
    internal val allowStun = networkRoute.allowStun
    private val reduceVideo = invite.video && app.alertPreferences.reduceCallVideo
    private val caller = invite.caller == self
    val peer = if (caller) invite.callee else invite.caller
    private val repository get() = app.repository
    private val relay = MessengerCallRelay(app, self)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progress by mutableStateOf(if (caller) DirectCallStage.Opening else DirectCallStage.Answering)
    private var route: DirectCallStage? = null
    private var retryingService by mutableStateOf(false)
    private var playbackPaused by mutableStateOf(false)
    val stage get() = directCallDisplayStage(progress, retryingService, connectedAt != null, playbackPaused)
    val output = CallAudioSelection()
    var connectedAt by mutableStateOf<Long?>(null)
        private set
    var connected by mutableStateOf(false)
        private set
    var cameraMasked by mutableStateOf(false)
        private set
    var voice by mutableStateOf(MessengerVoiceEffect.Original)
        private set
    var changingVoice by mutableStateOf(false)
        private set
    var voiceAvailable by mutableStateOf(false)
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
    private var initialRelayNetwork: Network? = null
    private var networkMonitor: ConnectivityManager.NetworkCallback? = null
    private var mediaDeadline: Job? = null
    private var onMuted: ((Boolean) -> Unit)? = null
    val browser = MessengerCallWebView(invite.video, status@ { value ->
        val now = SystemClock.elapsedRealtime()
        if (continuity.mediaTimeLeft(now) == 0L) {
            finish(mediaFailure())
            return@status
        }
        connected = value == "connected"
        continuity.mediaChanged(connected, now)
        if (connected) {
            mediaDeadline?.cancel()
            mediaDeadline = null
        } else if (continuity.established) watchMediaDeadline()
        if (connected && connectedAt == null) {
            connectedAt = now
            app.calls.recents.connected(self, invite.roomId)
            onMuted?.invoke(muted)
        }
        if (value == "reconnecting") route = null
        progress = when {
            connected -> DirectCallStage.Connected
            continuity.established -> DirectCallStage.Reconnecting
            value == "reconnecting" -> DirectCallStage.Retrying
            else -> DirectCallStage.Connecting
        }
    }, { reason ->
        finish(when {
            reason == "voice" -> "Couldn’t apply the voice effect. The call ended to protect your microphone."
            reason == "protection" -> CALL_FRAME_FAILURE
            reason == "route" || reason == "network" -> mediaFailure()
            reason == "negotiation" && progress == DirectCallStage.AwaitingReply -> mediaFailure()
            reason == "negotiation" -> "The phones couldn’t agree on a call connection. Check both have the latest update."
            else -> captureFailure()
        })
    }, audioOnly = withoutCamera, onRouteHint = { hint ->
        if (!completed && !continuity.established) {
            route = hint
            progress = hint
        }
    }, onRelayAudio = { tcp ->
        if (!completed && connected && relayOnly && app.repository.state.value.userId == self) {
            app.calls.relayRoutes.heard(initialRelayNetwork, app.calls.defaultNetwork(), tcp, SystemClock.elapsedRealtime())
            initialRelayNetwork = null
        }
    }, onPlaybackPaused = { paused ->
        if (!completed) playbackPaused = paused
    }, onVoiceChanged = {
        if (!completed && changingVoice) {
            voice = it
            changingVoice = false
        }
    }, onCameraUnavailable = {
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

    private fun captureFailure(): String = if (camera) CallStep.StartMedia.failureMessage
        else "Audio couldn’t start. Check Messenger’s microphone permission and update Android System WebView."

    private fun mediaFailure(): String = when {
        continuity.established -> "Call disconnected. Check your connection and try again."
        progress == DirectCallStage.StartingMedia -> captureFailure()
        progress == DirectCallStage.AwaitingOffer || progress == DirectCallStage.AwaitingReply ->
            "The other phone didn’t respond. Open Messenger on both phones and try again."
        else -> directCallRouteHelp(relayOnly, allowStun, route)
    }

    private fun accepted() {
        continuity.accepted(SystemClock.elapsedRealtime())
        watchMediaDeadline()
        observeNetwork()
    }

    // A blocked poll, missing offer or sleeping WebView must not keep setup
    // or an interrupted microphone alive. A retry never renews this deadline.
    private fun watchMediaDeadline() {
        if (mediaDeadline != null) return
        mediaDeadline = scope.launch {
            while (!completed) {
                val left = continuity.mediaTimeLeft(SystemClock.elapsedRealtime()) ?: break
                if (left == 0L) {
                    finish(mediaFailure())
                    break
                }
                // The service poll can outlast an entire setup retry. Check
                // the local renderer independently until media is verified.
                delay(minOf(left, CALL_AUDIO_CHECK_MS))
                if (!completed && (continuity.mediaTimeLeft(SystemClock.elapsedRealtime()) ?: 0L) > 0L)
                    browser.checkAudio()
            }
        }
    }

    private var headsetMonitor: AudioDeviceCallback? = null

    // A removal can be reported after Android has already changed the route.
    // End conservatively even when the removed headset might have been idle.
    private fun watchHeadsets(): Boolean = runCatching {
        val manager = checkNotNull(app.getSystemService(AudioManager::class.java))
        val monitor = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { it.isSink && it.type in setOf(
                        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_HEARING_AID) }) {
                    finish("Headset disconnected. Maximum Protection ended the call.")
                }
            }
        }
        manager.registerAudioDeviceCallback(monitor, Handler(Looper.getMainLooper()))
        headsetMonitor = monitor
    }.isSuccess

    @MainThread fun serviceStarted(microphoneStatus: (Boolean) -> Unit) {
        if (completed || begun) return
        begun = true
        if (VGuardMaximum.selected(app) && !watchHeadsets())
            return finish("Maximum Protection could not watch for headset changes.")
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

    @MainThread fun resumeAudio() {
        if (!completed && connected && playbackPaused && callScreenUnlocked(app)) browser.resumeAudio()
    }

    @MainThread fun changeVoice(effect: MessengerVoiceEffect) {
        if (completed || changingVoice || !connected || voice == effect ||
            !callScreenUnlocked(app) || repository.state.value.userId != self) return
        if (effect != MessengerVoiceEffect.Original && !runCatching {
                MessengerHardenedAccess(app).validUntil(self) != null
            }.getOrDefault(false)) {
            voiceAvailable = false
            return
        }
        changingVoice = true
        browser.changeVoice(effect)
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

    fun editCameraMask(enable: Boolean) {
        if (!connected || !camera || withoutCamera || !invite.video || completed ||
            !callScreenUnlocked(app) || repository.state.value.userId != self) return
        if (enable && !runCatching { MessengerHardenedAccess(app).validUntil(self) != null }.getOrDefault(false)) {
            cameraMessage = "Check Hardened access to use a camera mask."
            return
        }
        cameraMasked = enable
        browser.mask(enable)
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
        headsetMonitor?.let { callback ->
            headsetMonitor = null
            runCatching { app.getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(callback) }
        }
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

    // The invitation owns this selection through permission prompts, ringing and negotiation.
    // A missing half of an explicit review must never become consent to use the original tracks.
    private suspend fun checkedStartMedia(): Pair<CallMediaChoice, Boolean>? = withContext(Dispatchers.IO) {
        runCatching {
            if (repository.state.value.userId != self) return@runCatching null
            val useCamera = invite.video && !withoutCamera
            val active = MessengerHardenedAccess(app).validUntil(self) != null
            val media = if (reviewedMedia == null && mediaBaseline == null) {
                val saved = MessengerVoiceSettings(app)
                CallMediaChoice(saved.read(self, if (invite.video) VoiceUse.VideoCall else VoiceUse.VoiceCall),
                    useCamera && saved.maskOnStart(self))
            } else {
                val chosen = checkNotNull(reviewedMedia)
                check(reviewedCallMediaAllowed(app, self, invite.video, useCamera, chosen, checkNotNull(mediaBaseline)))
                chosen
            }
            check(!media.blur || useCamera)
            check(active || !media.blur && media.voice == MessengerVoiceEffect.Original)
            media to active
        }.getOrNull()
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
        suspend fun awaitSync() {
            if (repository.state.value.connection == MessengerConnection.Synced) return
            // Only wait for connection state. The independent local account,
            // room, trust and erasure observers can still end the call now.
            withTimeout(continuity.syncWaitMs(SystemClock.elapsedRealtime())) {
                repository.state.first {
                    it.connection == MessengerConnection.Synced || it.connection == MessengerConnection.SignedOut
                }
            }
        }
        suspend fun deliver(value: String, answering: Boolean = false) {
            sendSealedCallSignal(value, active = {
                !completed && (!answering || canAnswer()) &&
                    continuity.mediaTimeLeft(SystemClock.elapsedRealtime()) != 0L
            }, verify = {
                retryingService = true
                delay(400L)
                step = CallStep.VerifyPeer
                awaitSync()
                check(repository.checkCallPeer(invite.roomId, peer))
                step = CallStep.SendSignal
            }) { sameSignal ->
                withContext(Dispatchers.IO) { relay.send(invite.callId, sameSignal) }
            }
            retryingService = false
        }
        fun startupBlocked(): String? = when {
            VGuardMaximum.suspended(app, self) -> "Maximum Protection paused this call. Review phone and access checks."
            app.screenGuard.blocked -> "Calling stopped while your screen was shared."
            !relayOnly && (app.alertPreferences.relayOnly || app.calls.privacy.requiresRelay(invite)) ->
                "Call privacy changed. Start again to use relay only."
            else -> null
        }
        try {
            awaitSync()
            check(invite.isCurrent(invite.roomId, invite.caller, invite.callee) &&
                repository.checkCallPeer(invite.roomId, peer, refreshSavedCode = true))
            startupBlocked()?.let { return finish(it) }
            step = CallStep.StartMedia
            val checked = checkedStartMedia()
            val settingsChanged = "Check your voice and camera settings and Hardened access before trying again."
            if (checked == null) return finish(settingsChanged)
            val startup = checked.first
            voiceAvailable = checked.second
            cameraMasked = startup.blur
            voice = startup.voice
            var captureApproved = false
            // The activity may have paused before Compose ever attached the renderer.
            if (!callScreenUnlocked(app)) leaveScreen()
            browser.prepare(app)
            withTimeout(10_000) { browser.ready.await() }
            val mediaRelay = if (allowStun || relayOnly) withContext(Dispatchers.IO) { relay.mediaRelay() } else null
            if (!networkRoute.canStart(mediaRelay != null)) {
                finish(directCallRouteHelp(relayOnly, allowStun))
                return
            }
            startupBlocked()?.let { return finish(it) }
            if (caller) {
                // The relay exists before publishing the invitation; a missing service can't ring a contact.
                if (!canAnswer()) return expired()
                relayStarted = true
                step = CallStep.CreateSession
                withContext(Dispatchers.IO) { relay.create(invite) }
                step = CallStep.Invite
                if (!canAnswer()) return expired()
                startupBlocked()?.let { return finish(it) }
                check(repository.sendCallInvite(invite.roomId, invite))
                progress = DirectCallStage.Waiting
            } else {
                relayStarted = true
            }
            step = CallStep.StartMedia
            if (!canAnswer()) return expired()
            if (checkedStartMedia()?.first != startup) return finish(settingsChanged)
            if (relayOnly) initialRelayNetwork = app.calls.defaultNetwork()
            val preferTcp = relayOnly && app.calls.relayRoutes.preferTcp(initialRelayNetwork, SystemClock.elapsedRealtime())
            startupBlocked()?.let { return finish(it) }
            browser.start(caller, allowStun && !relayOnly, invite, mediaRelay, relayOnly, preferTcp, reduceVideo, voice, cameraMasked)
            if (!caller) {
                val accept = withTimeout(8000) { browser.outgoing.receive() }
                check(JSONObject(accept).getString("type") == "accept")
                accepted()
                step = CallStep.SealSignal
                val sealed = cipher.seal(accept)
                step = CallStep.SendSignal
                if (!canAnswer()) return expired()
                deliver(sealed, answering = true)
                expiry.cancel()
                progress = DirectCallStage.AwaitingOffer
            }
            var after = 0
            val started = SystemClock.elapsedRealtime()
            var nextTrustCheck = started + 12_000
            var nextAudioCheck = started
            var answered = !caller
            var waitingForDescription = false
            var queuedDescription: String? = null
            suspend fun verifyPeer(now: Long, force: Boolean = false) {
                if (now < nextTrustCheck && !force) return
                step = CallStep.VerifyPeer
                awaitSync()
                check(repository.checkCallPeer(invite.roomId, peer))
                // An early restart check cannot postpone the regular one.
                if (now >= nextTrustCheck) nextTrustCheck = now + 12_000
            }
            suspend fun verifyDescription(value: String) {
                val now = SystemClock.elapsedRealtime()
                check(!completed && answered && !continuity.timedOut(started, answered, now))
                val message = JSONObject(value)
                require(message.getString("type") == (if (caller) "offer" else "answer"))
                verifyPeer(now, force = message.opt("restart") == true ||
                    repository.state.value.connection != MessengerConnection.Synced)
            }
            suspend fun sendDescription(value: String) {
                startupBlocked()?.let { return finish(it) }
                val state = repository.state.value
                val now = SystemClock.elapsedRealtime()
                check(!completed && now - started <= 3_600_000L && !continuity.timedOut(started, answered, now))
                check(state.userId == self && state.recovery == MessengerRecovery.Ready &&
                    state.connection == MessengerConnection.Synced && !app.emergency.phase().blocksMessenger &&
                    state.rooms.any { it.permitsVerifiedDirectCall(invite.roomId, peer) })
                step = CallStep.SealSignal
                val sealed = cipher.seal(value)
                step = CallStep.SendSignal
                deliver(sealed)
                if (!continuity.established) {
                    progress = if (caller) DirectCallStage.AwaitingReply else route ?: DirectCallStage.CheckingPair
                }
                step = CallStep.ReadSignals
            }
            while (!completed) {
                val now = SystemClock.elapsedRealtime()
                if (now - started > 3_600_000L || (!answered && !canAnswer())) {
                    finish(if (answered) "Call ended." else "No answer.")
                    break
                }
                if (continuity.timedOut(started, answered, now)) {
                    finish(mediaFailure())
                    break
                }
                verifyPeer(now)
                if (connected && now >= nextAudioCheck) {
                    // Once connected use the existing poll loop. The setup
                    // and recovery deadline owns the checks while interrupted.
                    browser.checkAudio()
                    nextAudioCheck = SystemClock.elapsedRealtime() + CALL_AUDIO_CHECK_MS
                }
                while (true) {
                    // An accept or offer needs a local SDP reply before the other
                    // phone can advance. Permit one 5s candidate gathering pass
                    // plus a little startup time, so slower descriptions can go
                    // straight out rather than queuing behind another long poll.
                    val outgoing = queuedDescription?.also { queuedDescription = null } ?: if (waitingForDescription) {
                        waitingForDescription = false
                        val untilTrustCheck = (nextTrustCheck - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                        awaitCallDescription(browser.outgoing, minOf(5_500L, untilTrustCheck))
                    } else browser.outgoing.tryReceive().getOrNull()
                    if (outgoing == null || completed) break
                    verifyDescription(outgoing)
                    sendDescription(outgoing)
                }
                step = CallStep.ReadSignals
                val cursor = after
                val poll = pollWithCallDescriptions(browser.outgoing, poll = {
                    withContext(Dispatchers.IO) { relay.poll(invite.callId, cursor) }
                }, verify = ::verifyDescription, send = ::sendDescription)
                queuedDescription = poll.queued
                step = CallStep.ReadSignals
                val response = try {
                    poll.read.getOrThrow()
                } catch (error: IOException) {
                    val pause = continuity.retryPollAfter(error, SystemClock.elapsedRealtime()) ?: throw error
                    retryingService = true
                    // Return via the normal session and peer checks. Keep the cursor, keys,
                    // relay policy and media state unchanged while the network settles.
                    delay(pause)
                    continue
                }
                continuity.pollSucceeded()
                retryingService = false
                if (continuity.mediaTimeLeft(SystemClock.elapsedRealtime()) == 0L) {
                    finish(mediaFailure())
                    break
                }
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
                    if (!captureApproved && (type == "accept" || type == "offer")) {
                        startupBlocked()?.let { return finish(it) }
                        if (checkedStartMedia()?.first != startup) return finish(settingsChanged)
                        captureApproved = true
                    }
                    if (type == "accept") {
                        if (!canAnswer()) return expired()
                        answered = true
                        expiry.cancel()
                        accepted()
                    }
                    if (!continuity.established) {
                        route = null
                        progress = when {
                            type == "answer" -> DirectCallStage.CheckingPair
                            type == "accept" || progress == DirectCallStage.AwaitingOffer -> DirectCallStage.StartingMedia
                            else -> DirectCallStage.Retrying
                        }
                    }
                    browser.receive(plain)
                    waitingForDescription = type == "accept" || type == "offer"
                    after = seq
                }
                // Wake immediately for an ICE restart, including when Android
                // changes its route while the previous connection still looks up.
                if (!waitingForDescription && queuedDescription == null) {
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
    VerifyPeer("Open the chat to check this contact’s device and make sure both phones are online."),
    StartMedia("Couldn’t start the call. Check microphone, camera and Android System WebView access."),
    CreateSession("Couldn’t open the private call service. Try again in a moment."),
    Invite("Couldn’t send the encrypted invitation. Check both phones are online with the latest Messenger update."),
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
