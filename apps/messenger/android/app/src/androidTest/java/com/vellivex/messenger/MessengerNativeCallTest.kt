package com.vellivex.messenger

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.ViewGroup
import android.view.View
import android.view.MotionEvent
import android.view.InputDevice
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class MessengerNativeCallTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as MessengerApplication

    private inner class CallPair(val caller: MatrixRepository, val room: String, namespace: String) {
        val recipient = app.repository
        val callerId = requireNotNull(caller.state.value.userId)
        val calleeId = requireNotNull(recipient.state.value.userId)
        val relay = MessengerCallRelay(context, callerId, namespace)

        suspend fun ring(video: Boolean): MessengerCallInvite {
            val invite = newMessengerCallInvite(room, callerId, calleeId, video)
            withContext(Dispatchers.IO) { relay.create(invite) }
            withTimeout(15_000) { caller.state.first { it.connection == MessengerConnection.Synced && it.canSend } }
            val sent = caller.sendCallInvite(room, invite)
            assertTrue("Synthetic invite failed (connection=${caller.state.value.connection}, verified=${caller.state.value.canSend}, error=${caller.state.value.error})", sent)
            return invite
        }
    }

    private suspend fun withAccounts(test: suspend (CallPair) -> Unit) {
        val fixture = localFixture()
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish")) { "Use a dedicated emulator with virtual media." }
        check(!MessengerAppLockStore(context).enabled && !MessengerSessionStore(context, "default").exists()) {
            "Call admission requires a fresh dedicated app install."
        }
        val id = UUID.randomUUID().toString()
        val namespace = "call-peer-$id"
        val caller = MatrixRepository(context, namespace)
        try {
            for ((user, repository) in listOf("callee" to app.repository, "caller" to caller)) {
                fixture.signIn(repository, "$user-$id@example.test")
                fixture.createRecoveryFor(repository).fill('\u0000')
                withTimeout(60_000) { repository.state.first { it.recovery == MessengerRecovery.Ready } }
            }
            val room = directRoom(caller, app.repository)
            verifyPair(caller, app.repository, room)
            app.repository.closeRoom()
            assertNull(app.repository.state.value.selectedRoomId)
            test(CallPair(caller, room, namespace))
        } finally {
            try { app.repository.signOut() } finally {
                try { caller.close() } finally { MessengerSessionStore(context, namespace).clear() }
            }
        }
    }

    @Test fun voiceCanBeAnsweredFromInboxAndExchangesAudio() = acceptsFromInbox(video = false)
    @Test fun videoCanBeAnsweredFromInboxAndExchangesVideo() = acceptsFromInbox(video = true)

    private fun acceptsFromInbox(video: Boolean) = runBlocking<Unit> {
        val promptForMicrophone = !video && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        if (video) {
            grant(Manifest.permission.RECORD_AUDIO)
            grant(Manifest.permission.CAMERA)
        }
        withAccounts { pair ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitText("Messages")
                // The peer has a different account, session store, call cipher and WebRTC engine.
                // The caller uses the guest's isolated virtual microphone and generated video.
                // The Android camera belongs exclusively to the recipient's real call window.
                val failure = AtomicReference<String?>()
                val recipientFailure = AtomicReference<String?>()
                val engine = MessengerCallWebView(video, {}, failure::set)
                lateinit var peerWindow: FrameLayout
                lateinit var peerWeb: WebView
                scenario.onActivity { activity ->
                    peerWindow = engine.create(activity)
                    peerWeb = peerWindow.getChildAt(0) as WebView
                    activity.findViewById<ViewGroup>(android.R.id.content).addView(peerWindow,
                        FrameLayout.LayoutParams(8, 8, android.view.Gravity.BOTTOM or android.view.Gravity.END))
                }
                MessengerCallTestDiagnostics.observer = recipientFailure::set
                try {
                    withTimeout(12_000) { engine.ready.await() }
                    check(evaluate(peerWeb, TEST_TRACKS) == "true")
                    val invite = pair.ring(video)
                    val cipher = MessengerCallCipher(invite, pair.callerId)
                    try {
                        withContext(Dispatchers.Main) { engine.start(true, false) }
                        awaitText(if (video) "Incoming video call" else "Incoming voice call")
                        assertNull("Ringing must not open the sending chat", pair.recipient.state.value.selectedRoomId)
                        tapText("Answer")
                        if (promptForMicrophone) {
                            allowMicrophone()
                            assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
                        }
                        awaitText("End call")
                        val receivingWeb = observeRecipient(peerWeb)
                        var lastReceiver = "{}"
                        // The broker queues the recipient's consent before the sender can issue an offer.
                        var last = 0
                        var accepted = false
                        var sentOffer = false
                        var receivedAnswer = false
                        try {
                            withTimeout(85_000) {
                              while (true) {
                                if (hasTextOnScreen("End call")) {
                                    val snapshot = evaluate(receivingWeb, "window.fixtureReadLocal()")
                                    if (snapshot != "null" && snapshot != "undefined") lastReceiver = snapshot
                                }
                                evaluate(peerWeb, "window.inspectFixtureMedia($video)")
                                check(recipientFailure.get() == null && hasTextOnScreen("End call")) {
                                    "Recipient ended before media. accept=$accepted offer=$sentOffer answer=$receivedAnswer " +
                                        callEvidence(peerWeb, recipientFailure.get()) + " receiverMedia=$lastReceiver"
                                }
                                check(failure.get() == null) {
                                    "Second WebRTC endpoint failed: ${failure.get()}; accept=$accepted offer=$sentOffer answer=$receivedAnswer " +
                                        callEvidence(peerWeb, recipientFailure.get()) + " receiverMedia=$lastReceiver"
                                }
                                while (true) {
                                    val message = engine.outgoing.tryReceive().getOrNull() ?: break
                                    val type = JSONObject(message).getString("type")
                                    check(accepted && type == "offer")
                                    sentOffer = true
                                    withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(message)) }
                                }
                                if (receivedAnswer) {
                                    // Last poll returned the answer; wait for actual received RTP below.
                                    val local = JSONObject(lastReceiver)
                                    if (evaluate(peerWeb, "window.inspectFixtureMedia($video)") == "true" &&
                                        local.optLong("audioRx") > 0 && (!video || local.optLong("videoRx") > 0)) break
                                    delay(200)
                                    continue
                                }
                                val result = try {
                                    withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, last) }
                                } catch (error: MessengerCallRelay.RelayError) {
                                    throw AssertionError("Caller poll HTTP ${error.status}; accept=$accepted offer=$sentOffer answer=$receivedAnswer " +
                                        callEvidence(peerWeb, recipientFailure.get()) + " receiverMedia=$lastReceiver", error)
                                }
                                check(!result.getBoolean("ended")) { "Call ended before media arrived at the caller" }
                                val events = result.getJSONArray("events")
                                for (n in 0 until events.length()) {
                                    val event = events.getJSONObject(n)
                                    assertEquals(last + 1, event.getInt("seq"))
                                    val message = cipher.open(event.getString("data"))
                                    when (JSONObject(message).getString("type")) {
                                        "accept" -> { assertFalse(accepted); accepted = true }
                                        "answer" -> { assertTrue(accepted && sentOffer); receivedAnswer = true }
                                        else -> error("Unexpected signaling message")
                                    }
                                    withContext(Dispatchers.Main) { engine.receive(message) }
                                    last++
                                }
                                delay(700)
                              }
                            }
                        } catch (timeout: TimeoutCancellationException) {
                            throw AssertionError("Call did not exchange media. accept=$accepted offer=$sentOffer answer=$receivedAnswer " +
                                callEvidence(peerWeb, recipientFailure.get()) + " receiverMedia=$lastReceiver", timeout)
                        }
                        assertTrue(accepted && sentOffer && receivedAnswer)
                        awaitText("Connected")
                        awaitText("Mute")
                        if (video) awaitText("Camera off")
                        tapText("End call")
                        withTimeout(15_000) {
                            while (!withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, last).getBoolean("ended") }) delay(200)
                        }
                    } finally {
                        cipher.close()
                        runCatching { withContext(Dispatchers.IO) { pair.relay.end(invite.callId) } }
                    }
                } finally {
                    MessengerCallTestDiagnostics.observer = null
                    scenario.onActivity {
                        engine.close()
                        (peerWindow.parent as? ViewGroup)?.removeView(peerWindow)
                    }
                }
                // Reverse roles using the app’s actual outgoing controls. The peer receives a
                // fresh encrypted invitation and declining it must stop the caller’s window.
                assertTrue(pair.recipient.openRoom(pair.room))
                val mode = if (video) "Video call" else "Voice call"
                awaitText(mode)
                tapText(mode)
                awaitText("Call")
                tapText("Call")
                val outgoing = withTimeout(35_000) {
                    pair.caller.state.first { state -> state.messages.any { event ->
                        !event.own && event.callInvite?.isCurrent(pair.room, pair.calleeId, pair.callerId) == true
                    } }
                }.messages.firstNotNullOf { event ->
                    event.callInvite?.takeIf { !event.own && it.isCurrent(pair.room, pair.calleeId, pair.callerId) }
                }
                assertEquals(video, outgoing.video)
                awaitText("End call")
                withContext(Dispatchers.IO) { pair.relay.end(outgoing.callId) }
                awaitSurface("call closed", 15_000) { !hasTextOnScreen("End call") }
            }
        }
    }

    private fun grant(permission: String) = instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)

    private fun awaitSurface(label: String, timeoutMs: Long = 20_000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready()) return
            SystemClock.sleep(80)
        }
        val focusedPackage = instrumentation.uiAutomation.rootInActiveWindow?.packageName
        throw AssertionError("Android did not reach $label (focusedPackage=$focusedPackage, connection=${app.repository.state.value.connection}, recovery=${app.repository.state.value.recovery})")
    }

    private fun awaitText(value: String) = awaitSurface(value) { hasTextOnScreen(value) }
    private fun tapText(value: String) = awaitSurface(value) {
        val point = targetOnScreen(value)
        if (point == null) false else {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, point.first, point.second, 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    instrumentation.sendPointerSync(event)
                } finally { event.recycle() }
            }
            true
        }
    }

    private fun allowMicrophone() = awaitSurface("microphone permission") {
        val root = instrumentation.uiAutomation.rootInActiveWindow
        root != null && root.packageName?.toString()?.endsWith(".permissioncontroller") == true &&
            findLabel(root, "While using the app")?.let(::click) == true
    }

    // Read the running Activity and dialog trees on their normal looper. No Compose test
    // rule or test dispatcher controls the application or any signaling coroutine.
    private fun targetOnScreen(value: String): Pair<Float, Float>? {
        var point: Pair<Float, Float>? = null
        fun match(node: SemanticsNode): Boolean {
            val text = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
            val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            return text.any { it.text.equals(value, ignoreCase = true) } ||
                descriptions.any { it.equals(value, ignoreCase = true) }
        }
        fun visitNode(node: SemanticsNode, root: View) {
            if (point != null) return
            val bounds = node.boundsInRoot
            if (match(node) && !bounds.isEmpty) {
                val screen = IntArray(2)
                root.getLocationOnScreen(screen)
                point = screen[0] + bounds.center.x to screen[1] + bounds.center.y
            } else node.children.forEach { visitNode(it, root) }
        }
        fun visitView(view: View) {
            if (point != null || !view.isShown) return
            if (view is ViewRootForTest) {
                visitNode(view.semanticsOwner.rootSemanticsNode, view.view)
            } else if (view is ViewGroup) for (n in 0 until view.childCount) visitView(view.getChildAt(n))
        }
        instrumentation.runOnMainSync {
            WindowInspector.getGlobalWindowViews().asReversed().filter { it.hasWindowFocus() }.forEach(::visitView)
        }
        return point
    }

    private fun findLabel(root: AccessibilityNodeInfo, value: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByText(value).firstOrNull { node ->
            node.isVisibleToUser && (node.text?.toString()?.trim()?.equals(value, ignoreCase = true) == true ||
                node.contentDescription?.toString()?.contains(value, ignoreCase = true) == true)
        }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return false
    }

    private fun hasTextOnScreen(text: String) = targetOnScreen(text) != null

    private fun observeRecipient(peer: WebView): WebView {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var found: WebView? = null
        fun find(view: android.view.View) {
            if (view is WebView && view !== peer && view.isShown && view.url == "https://appassets.androidplatform.net/call.html") found = view
            else if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))
        }
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync { android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::find) }
            val web = found
            if (web != null && evaluate(web, RECEIVER_OBSERVER) == "true") return web
            SystemClock.sleep(100)
        }
        error("The real Android call window did not mount its WebRTC document")
    }

    private fun callEvidence(web: WebView, fault: String?): String {
        val labels = listOf("Answering…", "Connecting…", "Connected", "End call", "Messenger is locked",
            "The call ended or the private call service is unavailable.", "Couldn’t start the call. Check microphone, camera and Android System WebView access.")
        val visible = labels.filter(::hasTextOnScreen)
        // Refresh as soon as a failure occurs too: a route failure can happen before the
        // test ever reaches the normal received-answer packet counters.
        evaluate(web, "window.inspectFixtureMedia(false)")
        val peer = evaluate(web, """({capture:window.fixtureCapture || 'none', ice:window.fixturePeer?.iceConnectionState || 'none',
           local:window.fixturePeer?.localDescription?.type || 'none', remote:window.fixturePeer?.remoteDescription?.type || 'none',
           audioRx:window.fixtureAudioRx || 0, videoRx:window.fixtureVideoRx || 0, audioTx:window.fixtureAudioTx || 0,
           candidates:window.fixtureCandidates || {}, pairs:window.fixturePairs || {}, dtls:window.fixtureDtls || 'none'})""")
        return "recipient=$visible fault=$fault peer=$peer"
    }

    private fun evaluate(web: WebView, expression: String): String {
        val complete = CountDownLatch(1)
        val result = AtomicReference("")
        instrumentation.runOnMainSync { web.evaluateJavascript(expression) { value -> result.set(value); complete.countDown() } }
        check(complete.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    companion object {
        // Pass all arguments through untouched. Read only stage, description types and media counters.
        private val RECEIVER_OBSERVER = """
            (() => {
                if (typeof window.callReceive !== 'function') return false;
                if (window.fixtureReadLocal) return true;
                const receive = window.callReceive;
                window.callReceive = function(data) {
                    window.fixtureInput = ['offer','accept','answer'].includes(data.type) ? data.type : 'other';
                    return receive(data);
                };
                const mic = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                navigator.mediaDevices.getUserMedia = async function(...args) {
                    window.fixtureCapture = 'requesting';
                    const stream = await mic(...args);
                    window.fixtureCapture = 'live';
                    return stream;
                };
                const Peer = window.RTCPeerConnection;
                window.RTCPeerConnection = class extends Peer {
                    constructor(...args) { super(...args); window.fixturePeer = this; }
                };
                window.fixtureReadLocal = () => {
                    const pc = window.fixturePeer;
                    if (pc && pc.iceConnectionState !== 'closed') pc.getStats().then(stats => {
                        const rows = Array.from(stats.values());
                        window.fixtureReceivedAudio = rows.find(r => r.type === 'inbound-rtp' && r.kind === 'audio')?.bytesReceived || 0;
                        window.fixtureReceivedFrames = rows.find(r => r.type === 'inbound-rtp' && r.kind === 'video')?.framesDecoded || 0;
                    });
                    return {signal:window.fixtureInput || 'none', capture:window.fixtureCapture || 'none',
                       ice:pc?.iceConnectionState || 'none', local:pc?.localDescription?.type || 'none',
                       remote:pc?.remoteDescription?.type || 'none', audioRx:window.fixtureReceivedAudio || 0,
                       videoRx:window.fixtureReceivedFrames || 0};
                };
                return true;
            })()
        """.trimIndent()

        private val TEST_TRACKS = """
            (() => {
                const Peer = window.RTCPeerConnection;
                window.RTCPeerConnection = class extends Peer {
                    constructor(...args) { super(...args); window.fixturePeer = this; }
                };
                const realCapture = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                navigator.mediaDevices.getUserMedia = async (request) => {
                    window.fixtureCapture = 'requesting';
                    const stream = await realCapture({audio:request.audio, video:false});
                    window.fixtureCapture = 'live';
                    if (request.video) {
                        const canvas = document.createElement('canvas');
                        canvas.width = 96;
                        canvas.height = 64;
                        const g = canvas.getContext('2d');
                        let count = 0;
                        const paint = () => {
                            g.fillStyle = count++ % 2 ? 'red' : 'blue';
                            g.fillRect(0, 0, canvas.width, canvas.height);
                        };
                        paint();
                        setInterval(paint, 100);
                        stream.addTrack(canvas.captureStream(10).getVideoTracks()[0]);
                    }
                    return stream;
                };
                window.inspectFixtureMedia = video => {
                    const pc = window.fixturePeer;
                    if (pc && pc.iceConnectionState !== 'closed') pc.getStats().then(stats => {
                        const reports = Array.from(stats.values());
                        const types = new Set(['host', 'srflx', 'prflx', 'relay']);
                        const protocols = new Set(['udp','tcp','tls']);
                        const modes = new Set(['succeeded','failed','waiting','frozen','in-progress']);
                        const candidates = {};
                        const pairs = {};
                        for (const r of reports) {
                            if (r.type === 'local-candidate' || r.type === 'remote-candidate') {
                                const type = types.has(r.candidateType) ? r.candidateType : 'other';
                                const protocol = protocols.has(r.protocol) ? r.protocol : 'other';
                                const k = r.type + '/' + type + '/' + protocol;
                                candidates[k] = (candidates[k] || 0) + 1;
                            } else if (r.type === 'candidate-pair') {
                                const k = modes.has(r.state) ? r.state : 'other';
                                pairs[k] = (pairs[k] || 0) + 1;
                            }
                        }
                        window.fixtureCandidates = candidates;
                        window.fixturePairs = pairs;
                        window.fixtureDtls = reports.find(r => r.type === 'transport')?.dtlsState || 'none';
                        window.fixtureAudioRx = reports.find(r => r.type === 'inbound-rtp' && r.kind === 'audio')?.bytesReceived || 0;
                        window.fixtureVideoRx = reports.find(r => r.type === 'inbound-rtp' && r.kind === 'video')?.framesDecoded || 0;
                        window.fixtureAudioTx = reports.find(r => r.type === 'outbound-rtp' && r.kind === 'audio')?.bytesSent || 0;
                        const audio = reports.some(r => r.type === 'inbound-rtp' && r.kind === 'audio' && r.bytesReceived > 0 && r.packetsReceived > 0);
                        const frames = reports.some(r => r.type === 'inbound-rtp' && r.kind === 'video' && r.framesDecoded > 0);
                        const sent = reports.some(r => r.type === 'outbound-rtp' && r.kind === 'audio' && r.packetsSent > 0);
                        window.fixtureComplete = audio && sent && (!video || frames);
                    });
                    return window.fixtureComplete === true;
                };
                return true;
            })()
        """.trimIndent()
    }
}
