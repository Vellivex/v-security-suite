package com.vellivex.messenger

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class MessengerIncomingCallTest {
    @get:Rule val compose = createEmptyComposeRule()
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
            assertTrue("Synthetic caller failed to send its encrypted invitation", caller.sendCallInvite(room, invite))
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
                // Give its test track a synthetic tone and moving video so camera capture belongs
                // exclusively to the recipient's real call window.
                val failure = AtomicReference<String?>()
                val engine = MessengerCallWebView(video, {}, failure::set)
                lateinit var peerWindow: FrameLayout
                lateinit var peerWeb: WebView
                scenario.onActivity { activity ->
                    peerWindow = engine.create(activity)
                    peerWeb = peerWindow.getChildAt(0) as WebView
                    activity.findViewById<ViewGroup>(android.R.id.content).addView(peerWindow,
                        FrameLayout.LayoutParams(8, 8, android.view.Gravity.BOTTOM or android.view.Gravity.END))
                }
                try {
                    withTimeout(12_000) { engine.ready.await() }
                    check(evaluate(peerWeb, TEST_TRACKS) == "true")
                    val invite = pair.ring(video)
                    val cipher = MessengerCallCipher(invite, pair.callerId)
                    try {
                        withContext(Dispatchers.Main) { engine.start(true, false) }
                        awaitText(if (video) "Incoming video call" else "Incoming voice call")
                        assertNull("Ringing must not open the sending chat", pair.recipient.state.value.selectedRoomId)
                        compose.onNodeWithTag("incoming_call_answer").performClick()
                        if (promptForMicrophone) {
                            chooseSystemAction("While using the app", notification = false)
                            assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
                        }
                        // The broker queues the recipient's consent before the sender can issue an offer.
                        var last = 0
                        var accepted = false
                        var sentOffer = false
                        var receivedAnswer = false
                        withTimeout(85_000) {
                            while (true) {
                                check(failure.get() == null) { "Second WebRTC endpoint failed: ${failure.get()}" }
                                while (true) {
                                    val message = engine.outgoing.tryReceive().getOrNull() ?: break
                                    val type = JSONObject(message).getString("type")
                                    check(accepted && type == "offer")
                                    sentOffer = true
                                    withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(message)) }
                                }
                                if (receivedAnswer) {
                                    // Last poll returned the answer; wait for actual received RTP below.
                                    if (evaluate(peerWeb, "window.inspectFixtureMedia($video)") == "true") break
                                    delay(200)
                                    continue
                                }
                                val result = withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, last) }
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
                                delay(100)
                            }
                        }
                        assertTrue(accepted && sentOffer && receivedAnswer)
                        awaitText("Connected")
                        awaitText("Mute")
                        if (video) awaitText("Camera off")
                        compose.onNodeWithText("End call").performClick()
                        withTimeout(15_000) {
                            while (!withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, last).getBoolean("ended") }) delay(200)
                        }
                    } finally {
                        cipher.close()
                        runCatching { withContext(Dispatchers.IO) { pair.relay.end(invite.callId) } }
                    }
                } finally {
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
                compose.onNodeWithText(mode).performClick()
                awaitText("Call")
                compose.onNodeWithText("Call").performClick()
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
                compose.waitUntil(15_000) { compose.onAllNodes(hasText("End call")).fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    @Test fun notificationAnswerWaitsForPinAndDeclineEndsTheCall() = runBlocking<Unit> {
        grant(Manifest.permission.POST_NOTIFICATIONS)
        grant(Manifest.permission.RECORD_AUDIO)
        withAccounts { pair ->
            val lock = MessengerAppLockStore(context)
            val pin = "536824"
            assertTrue(lock.enroll(pin))
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    unlock(pin)
                    awaitText("Messages")
                    scenario.onActivity { assertTrue(MessengerBackgroundSyncService.start(it)) }
                    withTimeout(10_000) { MessengerBackgroundSyncService.running.first { it } }
                    assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                    compose.waitUntil(12_000) { scenario.state == Lifecycle.State.CREATED }
                    shell("input keyevent KEYCODE_SLEEP")
                    val power = context.getSystemService(PowerManager::class.java)
                    try {
                        withTimeout(10_000) { while (power.isInteractive) delay(100) }
                        val declined = pair.ring(false)
                        val first = awaitNotification()
                        assertPrivateCall(first, pair, declined)
                        shell("input keyevent KEYCODE_WAKEUP")
                        shell("wm dismiss-keyguard")
                        withTimeout(10_000) { while (!power.isInteractive || context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) delay(100) }
                        chooseSystemAction("Decline")
                        withTimeout(15_000) { while (!withContext(Dispatchers.IO) { pair.relay.poll(declined.callId, 0).getBoolean("ended") }) delay(100) }
                        withTimeout(10_000) { while (callNotification() != null) delay(100) }
                        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                        val answered = pair.ring(false)
                        assertPrivateCall(awaitNotification(), pair, answered)
                        chooseSystemAction("Answer")
                        awaitText("Messenger is locked")
                        compose.onNodeWithText("End call").assertDoesNotExist()
                        val before = withContext(Dispatchers.IO) { pair.relay.poll(answered.callId, 0) }
                        assertFalse(before.getBoolean("ended"))
                        assertEquals("No microphone or acceptance before the app PIN", 0, before.getJSONArray("events").length())
                        unlock(pin)
                        val cipher = MessengerCallCipher(answered, pair.callerId)
                        try {
                            withTimeout(25_000) {
                                while (true) {
                                    val reply = withContext(Dispatchers.IO) { pair.relay.poll(answered.callId, 0) }
                                    check(!reply.getBoolean("ended"))
                                    val event = reply.getJSONArray("events").optJSONObject(0)
                                    if (event != null) {
                                        assertEquals("accept", JSONObject(cipher.open(event.getString("data"))).getString("type"))
                                        break
                                    }
                                    delay(100)
                                }
                            }
                            awaitText("End call")
                        } finally {
                            cipher.close()
                            withContext(Dispatchers.IO) { pair.relay.end(answered.callId) }
                        }
                    } finally {
                        shell("input keyevent KEYCODE_WAKEUP")
                        shell("wm dismiss-keyguard")
                    }
                }
            } finally {
                MessengerBackgroundSyncService.stop(context)
                assertTrue(lock.disable(pin))
            }
        }
    }

    private fun unlock(pin: String) {
        awaitText("Messenger is locked")
        compose.onNodeWithTag("app_lock_pin").performTextReplacement(pin)
        compose.onNodeWithTag("app_lock_submit").performClick()
    }

    private fun grant(permission: String) = instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
    private fun awaitText(value: String) = compose.waitUntil(20_000) {
        compose.onAllNodes(hasText(value)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    private fun callNotification(): Notification? = context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.notification.category == Notification.CATEGORY_CALL && it.notification.channelId == "vellivex_incoming_calls" }?.notification

    private suspend fun awaitNotification(): Notification = withTimeout(25_000) {
        var result = callNotification()
        while (result == null) { delay(150); result = callNotification() }
        result
    }

    private fun assertPrivateCall(notification: Notification, pair: CallPair, invite: MessengerCallInvite) {
        assertTrue(notification.actions.size >= 2)
        for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)) {
            val value = notification.extras.getCharSequence(key)?.toString().orEmpty()
            assertFalse(value.contains(pair.callerId) || value.contains(pair.room) || value.contains(invite.secret))
        }
    }

    private fun chooseSystemAction(label: String, notification: Boolean = true) {
        val automation = instrumentation.uiAutomation
        if (notification) assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
        fun click(node: AccessibilityNodeInfo?): Boolean {
            var current = node
            while (current != null) {
                if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                current = current.parent
            }
            return false
        }
        val deadline = SystemClock.elapsedRealtime() + 12_000
        var expanded = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = automation.rootInActiveWindow
            val packageName = root?.packageName?.toString().orEmpty()
            if (root != null && (if (notification) packageName == "com.android.systemui" else packageName.endsWith(".permissioncontroller"))) {
                val target = root.findAccessibilityNodeInfosByText(label).firstOrNull {
                    it.isVisibleToUser && (it.text?.toString()?.startsWith(label, true) == true ||
                        it.contentDescription?.toString()?.contains(label, true) == true)
                }
                if (click(target)) return
                if (notification && !expanded) expanded = root.findAccessibilityNodeInfosByText("Expand").any { it.isVisibleToUser && click(it) }
            }
            SystemClock.sleep(180)
        }
        fail("Android did not show the system action: $label")
    }

    private fun evaluate(web: WebView, expression: String): String {
        val complete = CountDownLatch(1)
        val result = AtomicReference("")
        instrumentation.runOnMainSync { web.evaluateJavascript(expression) { value -> result.set(value); complete.countDown() } }
        check(complete.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    companion object {
        private val TEST_TRACKS = """
            (() => {
                const Peer = window.RTCPeerConnection;
                window.RTCPeerConnection = class extends Peer {
                    constructor(...args) { super(...args); window.fixturePeer = this; }
                };
                navigator.mediaDevices.getUserMedia = async (request) => {
                    const audio = new AudioContext();
                    await audio.resume();
                    const output = audio.createMediaStreamDestination();
                    const tone = audio.createOscillator();
                    tone.connect(output);
                    tone.start();
                    const stream = output.stream;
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
                    if (pc) pc.getStats().then(stats => {
                        const reports = Array.from(stats.values());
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
