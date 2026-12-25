package com.vellivex.messenger

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class MessengerIncomingCallTest {
    // The relay emits from IO. Queue recomposition on the UI test clock so an
    // incoming dialog cannot be constructed inline on the emitting thread.
    @get:Rule val compose = createEmptyComposeRule(effectContext = StandardTestDispatcher())
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as MessengerApplication

    private inner class CallPair(val caller: MatrixRepository, val room: String, namespace: String) {
        val recipient = app.repository
        val callerId = requireNotNull(caller.state.value.userId)
        val calleeId = requireNotNull(recipient.state.value.userId)
        val relay = MessengerCallRelay(context, callerId, namespace)

        suspend fun ring(video: Boolean): MessengerCallInvite {
            assertTrue("Synthetic caller could not open its own conversation", caller.openRoom(room))
            try {
                withTimeout(15_000) {
                    caller.state.first { state ->
                        state.connection == MessengerConnection.Synced && state.recovery == MessengerRecovery.Ready &&
                            state.selectedRoomId == room && state.rooms.any {
                                it.id == room && it.peerId == calleeId && it.peerVerified && it.encrypted &&
                                    !it.isGroup && it.membership == MessengerMembership.Joined
                            }
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                throw AssertionError("Synthetic caller did not reach a synced verified conversation: " +
                    "connection=${caller.state.value.connection}, selected=${caller.state.value.selectedRoomId == room}, verified=${caller.state.value.canSend}", timeout)
            }
            val invite = newMessengerCallInvite(room, callerId, calleeId, video)
            withContext(Dispatchers.IO) { relay.create(invite) }
            val sent = caller.sendCallInvite(room, invite)
            assertTrue("Synthetic invite failed (connection=${caller.state.value.connection}, verified=${caller.state.value.canSend}, error=${caller.state.value.error})", sent)
            mark("encrypted invitation sent")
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
            assertTrue(caller.openRoom(room))
            assertTrue(app.repository.openRoom(room))
            awaitAutomaticContact(caller, room)
            awaitAutomaticContact(app.repository, room)
            assertNull(caller.state.value.verification)
            assertNull(app.repository.state.value.verification)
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
        grant(Manifest.permission.POST_NOTIFICATIONS)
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
                        withContext(Dispatchers.Main) { engine.start(true, false, invite) }
                        awaitText(if (video) "Incoming video call" else "Incoming voice call")
                        mark("incoming call card displayed")
                        assertNull("Ringing must not open the sending chat", pair.recipient.state.value.selectedRoomId)
                        openPreview()
                        compose.onNodeWithTag("pre_call_record").assertExists()
                        if (video) compose.onNodeWithTag("pre_call_camera").assertExists()
                        else compose.onNodeWithTag("pre_call_camera").assertDoesNotExist()
                        assertNull("Previewing the controls cannot answer", app.calls.current)
                        assertEquals(invite, pair.recipient.incomingCall.value)
                        compose.onNodeWithTag("pre_call_apply").performClick()
                        compose.waitUntil(8_000) {
                            compose.onAllNodes(hasTestTag("pre_call_editor")).fetchSemanticsNodes().isEmpty()
                        }
                        assertNull("Applying preferences cannot answer", app.calls.current)
                        mark("preview closed without accepting")
                        compose.onNodeWithTag("incoming_call_answer").assertIsDisplayed().assertIsEnabled().performClick()
                        if (video) compose.waitUntil(8_000) { app.calls.current?.invite == invite }
                        mark("answer tapped")
                        if (promptForMicrophone) {
                            allowMicrophone()
                            assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
                        }
                        awaitText("End call")
                        mark("active call displayed")
                        val receivingWeb = observeRecipient(peerWeb)
                        mark("recipient WebRTC page ready")
                        var lastReceiver = "{}"
                        // The broker queues the recipient's consent before the sender can issue an offer.
                        var last = 0
                        var accepted = false
                        var sentOffer = false
                        var sentOfferCount = 0
                        var receivedAnswer = false
                        try {
                            withTimeout(85_000) {
                              while (true) {
                                // In instrumentation this clock drives the actual recipient's
                                // LaunchedEffect polling delay. Waiting for an idle UI does not.
                                compose.mainClock.advanceTimeBy(700)
                                compose.waitForIdle()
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
                                    // A single caller-led restart requires its own authenticated answer.
                                    assertEquals(sentOfferCount > 0, JSONObject(message).optBoolean("restart"))
                                    sentOfferCount += 1
                                    mark("offer ready")
                                    assertTrue(sentOfferCount <= 2)
                                    receivedAnswer = false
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
                                        "accept" -> { assertFalse(accepted); accepted = true; mark("accept received") }
                                        "answer" -> { assertTrue(accepted && sentOffer); receivedAnswer = true; mark("answer received") }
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
                        mark(if (video) "both endpoints received audio and decoded video frames" else "both endpoints received audio")
                        awaitText("Connected")
                        awaitText("Mute")
                        if (video) {
                            awaitText("Camera off")
                            checkFullscreenVideo(receivingWeb)
                        }
                        scenario.onActivity { assertFalse("A direct call already owns the media devices", app.calls.claimGroupCall()) }
                        verifyBackgroundMedia(scenario, peerWeb, receivingWeb, video)
                        if (video) compose.onNodeWithText("End call").performClick()
                        awaitCallClosed()
                        withTimeout(10_000) { while (ongoingCallNotification() != null || app.calls.current != null) delay(100) }
                        try {
                            withTimeout(15_000) {
                                while (!withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, last).getBoolean("ended") }) {
                                    compose.mainClock.advanceTimeBy(700)
                                    delay(700)
                                }
                            }
                        } catch (timeout: TimeoutCancellationException) {
                            throw AssertionError("Both endpoints received media and the recipient closed its window, but the caller did not receive hangup", timeout)
                        }
                        mark("callee hangup confirmed at caller")
                        if (!video) {
                            scenario.onActivity { assertTrue(app.calls.claimGroupCall()) }
                            try {
                                val busy = pair.ring(false)
                                withTimeout(20_000) {
                                    val remoteEnd = async(Dispatchers.IO) {
                                        while (!pair.relay.poll(busy.callId, 0).getBoolean("ended")) delay(150)
                                    }
                                    // The legacy caller can long-poll while Compose processes the recipient's busy decline.
                                    while (!remoteEnd.isCompleted) {
                                        compose.mainClock.advanceTimeBy(150)
                                        delay(150)
                                    }
                                    remoteEnd.await()
                                }
                                compose.onNodeWithTag("incoming_call_answer").assertDoesNotExist()
                            } finally { scenario.onActivity { app.calls.releaseGroupCall() } }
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
                val mode = if (video) "Video call" else "Voice call"
                openReverseCall(pair, mode)
                awaitText("Call")
                previewBeforeDialling(pair, video)
                compose.onNodeWithText("Call").performClick()
                awaitText("End call")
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
                awaitCallClosed()
                mark("reverse call initiated with Android UI and remote decline received")
            }
        }
    }

    private fun ongoingCallNotification(): Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == MessengerActiveCallService.ID }?.notification

    private fun previewControl(tag: String): SemanticsNodeInteraction {
        // ScrollBy runs on the controlled Compose dispatcher. Give each scroll a
        // frame and a finite number of attempts, even with a clipped video card.
        val target = compose.onNodeWithTag(tag)
        repeat(7) { attempt ->
            val node = target.fetchSemanticsNode()
            if (node.size.height > 0 && node.boundsInRoot.height >= node.size.height - 1f) {
                mark("$tag displayed after $attempt scrolls")
                return target.assertIsDisplayed()
            }
            if (attempt == 6) throw AssertionError("$tag still clipped after six scrolls")
            val panel = compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(tag)))
            val box = panel.fetchSemanticsNode().boundsInRoot
            assertTrue("Call review panel needs visible space", box.height > 0f)
            val delta = node.positionInRoot.y + node.size.height / 2f - box.center.y
            panel.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, delta) }
            compose.mainClock.advanceTimeBy(700)
            compose.waitForIdle()
        }
        throw AssertionError("Preview control unavailable")
    }

    private fun openPreview() {
        compose.onNodeWithTag("direct_call_privacy").assertExists()
        previewControl("pre_call_setup").assertIsEnabled().performClick()
        compose.onNodeWithTag("pre_call_editor").assertIsDisplayed()
        mark("preview editor displayed")
    }

    private fun previewBeforeDialling(pair: CallPair, video: Boolean) {
        openPreview()
        if (video) {
            previewControl("pre_call_camera").performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("pre_call_frame")).fetchSemanticsNodes().size == 1
            }
            previewControl("pre_call_frame").assertIsDisplayed()
            previewControl("pre_call_camera").performClick()
            compose.onNodeWithTag("pre_call_frame").assertDoesNotExist()
        } else {
            previewControl("pre_call_record").performClick()
            awaitText("Play sample")
            previewControl("pre_call_play").performClick()
            awaitText("Playing your sample…")
            awaitText("Play sample")
            compose.onNodeWithText("Couldn’t preview this voice. No call was started.").assertDoesNotExist()
            compose.onNodeWithText("Preview timed out. Try again.").assertDoesNotExist()
        }
        compose.onNodeWithTag("pre_call_apply").performClick()
        compose.onNodeWithTag("pre_call_editor").assertDoesNotExist()
        assertNull("No call before explicit dial", app.calls.current)
        assertNull(ongoingCallNotification())
        assertFalse(pair.caller.state.value.messages.any {
            !it.own && it.callInvite?.isCurrent(pair.room,pair.calleeId,pair.callerId) == true
        })
        mark(if (video) "local camera preview closed before dial" else "local audio preview closed before dial")
    }

    private suspend fun openReverseCall(pair: CallPair, mode: String) {
        var keyboardVisible = false
        var hideRequested = false
        try {
            // Hangup can finish before focus returns from the call window or sync reconnects.
            compose.waitUntil(20_000) {
                val state = pair.recipient.state.value
                state.userId == pair.calleeId && state.connection == MessengerConnection.Synced &&
                    state.recovery == MessengerRecovery.Ready && !state.busy && pinWindowReady()
            }
            assertTrue("Could not open the reverse call conversation", pair.recipient.openRoom(pair.room))
            compose.waitUntil(20_000) {
                val state = pair.recipient.state.value
                if (!state.readyForReverseCall(pair.calleeId, pair.callerId, pair.room) || !pinWindowReady())
                    return@waitUntil false
                // A lingering PIN keyboard hides direct-call controls in Chat. Dismiss only
                // that keyboard. A generic Back action could navigate away from the room.
                keyboardVisible = compose.runOnUiThread {
                    val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull() ?: return@runOnUiThread false
                    val decor = activity.window.decorView
                    val ime = WindowInsetsCompat.Type.ime()
                    val visible = (ViewCompat.getRootWindowInsets(decor)?.getInsets(ime)?.bottom ?: 0) > 0
                    if (visible && activity.hasWindowFocus() && !hideRequested) {
                        WindowCompat.getInsetsController(activity.window, decor).hide(ime)
                        hideRequested = true
                    }
                    visible
                }
                !keyboardVisible && compose.onAllNodes(hasText(mode) and isEnabled()).fetchSemanticsNodes().size == 1
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val state = pair.recipient.state.value
            throw AssertionError("Reverse call did not become available. connection=" + state.connection +
                ", selected=" + (state.selectedRoomId == pair.room) + ", verified=" + state.canSend +
                ", focus=" + pinWindowReady() + ", keyboard=" + keyboardVisible +
                ", " + pair.recipient.setupTestStatus(pair.room), timeout)
        }
        compose.onNodeWithText(mode).assertIsDisplayed().performClick()
    }

    @Test fun screenOffBeforeConnectionKeepsVideoCallAudio() = runBlocking<Unit> {
        grant(Manifest.permission.POST_NOTIFICATIONS)
        grant(Manifest.permission.RECORD_AUDIO)
        withAccounts { pair ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitText("Messages")
                val cameraBefore = context.checkSelfPermission(Manifest.permission.CAMERA)
                exerciseSleepingSetup(scenario, pair, outgoing = false, withoutCamera = true)
                assertEquals(cameraBefore, context.checkSelfPermission(Manifest.permission.CAMERA))
                grant(Manifest.permission.CAMERA)
                exerciseSleepingSetup(scenario, pair, outgoing = false)
                exerciseSleepingSetup(scenario, pair, outgoing = true)
            }
        }
    }

    private suspend fun exerciseSleepingSetup(scenario: ActivityScenario<MainActivity>, pair: CallPair, outgoing: Boolean,
        withoutCamera: Boolean = false) {
        val role = if (outgoing) "caller" else "recipient"
        val fault = AtomicReference<String?>()
        val peer = MessengerCallWebView(true, {}, fault::set)
        lateinit var frame: FrameLayout
        lateinit var peerWeb: WebView
        scenario.onActivity { activity ->
            frame = peer.create(activity)
            peerWeb = frame.getChildAt(0) as WebView
            activity.findViewById<ViewGroup>(android.R.id.content).addView(frame,
                FrameLayout.LayoutParams(8, 8, android.view.Gravity.BOTTOM or android.view.Gravity.END))
        }
        try {
            withTimeout(12_000) { peer.ready.await() }
            check(evaluate(peerWeb, TEST_TRACKS) == "true")
            val invite = if (outgoing) {
                // Use the actual app controls. Only the second, isolated Matrix account is scripted.
                assertTrue(pair.recipient.openRoom(pair.room))
                awaitText("Video call")
                compose.onNodeWithText("Video call").performClick()
                awaitText("Call")
                compose.onNodeWithText("Call").performClick()
                awaitText("End call")
                val sent = requireNotNull(app.calls.current).invite
                val delivered = withTimeout(35_000) {
                    pair.caller.incomingCall.first { it?.callId == sent.callId }
                }
                assertTrue(delivered == sent && sent.video && sent.caller == pair.calleeId)
                assertTrue(pair.caller.consumeIncomingCall(sent.callId))
                sent
            } else {
                val incoming = pair.ring(true)
                awaitText("Incoming video call")
                compose.onNodeWithTag(if (withoutCamera) "incoming_call_audio_answer" else "incoming_call_answer")
                    .performSemanticsAction(SemanticsActions.OnClick) { click ->
                        assertTrue(click())
                        assertEquals("Answer must claim this call before a later screen-off can dispose the dialog",
                            incoming, app.calls.current?.invite)
                    }
                awaitText("End call")
                incoming
            }
            val call = requireNotNull(app.calls.current)
            assertTrue(call.invite == invite && call.connectedAt == null)
            assertEquals(withoutCamera, call.withoutCamera)
            if (withoutCamera) assertFalse(call.camera)
            val appWeb = observeRecipient(peerWeb)
            val cipher = MessengerCallCipher(invite, pair.callerId)
            try {
                // Hold the next genuine peer signal, so the emulator cannot establish
                // ICE or open the app's microphone/camera before screen-off.
                withContext(Dispatchers.Main) { peer.start(!outgoing, false, invite) }
                if (!outgoing) {
                    val accept = awaitPeerSignal(pair, invite, cipher, 0, "accept")
                    withContext(Dispatchers.Main) { peer.receive(accept) }
                }
                val held = withTimeout(20_000) { peer.outgoing.receive() }
                assertEquals(if (outgoing) "accept" else "offer", JSONObject(held).getString("type"))
                awaitText(if (outgoing) "Waiting for an answer…" else "Answer sent. Waiting for the caller’s phone.")
                assertTrue("The call must still be negotiating", call.connectedAt == null && app.calls.current === call)
                sleepDisplay()
                withTimeout(10_000) {
                    while (call.camera && app.calls.current === call) delay(75)
                }
                assertTrue("The $role lost its invitation before the peer responded",
                    app.calls.current === call && call.connectedAt == null && !call.camera && ongoingCallNotification() != null)
                mark("$role still negotiating with display asleep and camera paused")
                withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(held)) }
                val response = if (outgoing) awaitPeerSignal(pair, invite, cipher, 0, "offer")
                    else awaitPeerSignal(pair, invite, cipher, 1, "answer")
                withContext(Dispatchers.Main) { peer.receive(response) }
                if (outgoing) {
                    val answer = withTimeout(20_000) { peer.outgoing.receive() }
                    assertEquals("answer", JSONObject(answer).getString("type"))
                    withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(answer)) }
                }
                // Keep the second endpoint alive during setup. It may exchange one
                // more authenticated offer and answer before any media is flowing.
                coroutineScope {
                    val restart = launch {
                        if (outgoing) {
                            // The app placed the call. The app sent one offer so far.
                            delay(6_000)
                            val next = awaitPeerSignal(pair, invite, cipher, 1, "offer")
                            assertTrue(JSONObject(next).getBoolean("restart"))
                            withContext(Dispatchers.Main) { peer.receive(next) }
                            val reply = peer.outgoing.receive()
                            assertEquals("answer", JSONObject(reply).getString("type"))
                            assertTrue(JSONObject(reply).getBoolean("restart"))
                            withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(reply)) }
                        } else {
                            val next = peer.outgoing.receive()
                            assertEquals("offer", JSONObject(next).getString("type"))
                            assertTrue(JSONObject(next).getBoolean("restart"))
                            withContext(Dispatchers.IO) { pair.relay.send(invite.callId, cipher.seal(next)) }
                            // The app answered. Its first two signals were accept and answer.
                            val reply = awaitPeerSignal(pair, invite, cipher, 2, "answer")
                            assertTrue(JSONObject(reply).getBoolean("restart"))
                            withContext(Dispatchers.Main) { peer.receive(reply) }
                        }
                    }
                    try { proveSleepingAudio(call, appWeb, peerWeb, fault) }
                    finally { restart.cancelAndJoin() }
                }
                mark("$role exchanged two-way audio before wake with no camera request")
                wakeDisplay()
                awaitText("Connected")
                assertSame(call, app.calls.current)
                assertSame(appWeb, observeRecipient(peerWeb))
                assertCameraStayedOff(call, appWeb)
                if (withoutCamera) {
                    awaitText("Your camera stays off for this call.")
                    compose.onNodeWithText("Camera on").assertDoesNotExist()
                    compose.onNodeWithText("Flip").assertDoesNotExist()
                    scenario.onActivity {
                        call.toggleCamera()
                        call.browser.camera(true)
                        call.switchCamera()
                    }
                    assertCameraStayedOff(call, appWeb)
                    assertEquals("false", evaluate(appWeb, "window.MessengerCall.canCaptureCamera()"))
                    mark("camera-free Answer retained audio through sleep and refused camera restart")
                } else {
                    awaitText("Camera on")
                    compose.onNodeWithText("Camera on").performClick()
                    withTimeout(25_000) {
                        while (evaluate(peerWeb, "window.inspectFixtureMedia(true)") != "true") delay(250)
                    }
                    assertTrue(call.camera && call.connected)
                    mark("$role resumed sending video only after an explicit tap")
                }
                compose.onNodeWithText("End call").performClick()
                awaitCallClosed()
                withTimeout(10_000) { while (ongoingCallNotification() != null || app.calls.current != null) delay(100) }
            } finally {
                cipher.close()
                runCatching { withContext(Dispatchers.IO) { pair.relay.end(invite.callId) } }
            }
        } finally {
            withContext(Dispatchers.Main) {
                app.calls.end()
                peer.close()
                (frame.parent as? ViewGroup)?.removeView(frame)
            }
            wakeDisplay()
        }
    }

    private fun assertCameraStayedOff(call: MessengerActiveCall, appWeb: WebView) {
        assertFalse(call.camera)
        assertEquals("The app requested or attached a camera before Camera on", "true", evaluate(appWeb,
            "window.fixtureCameraRequests === 0 && window.fixturePeer.getSenders().every(s => s.track?.kind !== 'video')"))
    }

    private suspend fun proveSleepingAudio(call: MessengerActiveCall, appWeb: WebView, peer: WebView,
        failure: AtomicReference<String?>) {
        val power = context.getSystemService(PowerManager::class.java)
        var baseline: Pair<Long, Long>? = null
        withTimeout(30_000) {
            while (true) {
                delay(300)
                check(!power.isInteractive) { "Display woke before verifying audio" }
                check(app.calls.current === call && failure.get() == null) { "A peer ended during screen-off negotiation" }
                val ready = evaluate(peer, "window.inspectFixtureMedia(false)") == "true"
                val received = JSONObject(evaluate(appWeb, "window.fixtureReadLocal()")).optLong("audioRx")
                val other = evaluate(peer, "window.fixtureAudioRx || 0").toLong()
                if (!call.connected || !ready || received <= 0 || other <= 0) continue
                assertCameraStayedOff(call, appWeb)
                assertEquals(0L, evaluate(peer, "window.fixtureVideoRx || 0").toLong())
                val before = baseline
                if (before == null) baseline = received to other
                else if (received > before.first && other > before.second) break
            }
        }
    }

    private suspend fun verifyBackgroundMedia(scenario: ActivityScenario<MainActivity>, peer: WebView, recipient: WebView, video: Boolean) {
        val lock = MessengerAppLockStore(context)
        val pin = "483926"
        val manager = context.getSystemService(PowerManager::class.java)
        fun incomingAudio(): Pair<Long, Long> {
            evaluate(peer, "window.inspectFixtureMedia(false)")
            val other = evaluate(peer, "window.fixtureAudioRx || 0").toLong()
            return other to JSONObject(evaluate(recipient, "window.fixtureReadLocal()")).getLong("audioRx")
        }
        suspend fun proveAudio() {
            assertEquals("The receiving phone's microphone is still live", "true", evaluate(recipient,
                "window.fixturePeer.getSenders().some(s => s.track?.kind === 'audio' && s.track.readyState === 'live' && s.track.enabled && !s.track.muted)"))
            val before = incomingAudio()
            withTimeout(18_000) {
                do {
                    delay(400)
                    val now = incomingAudio()
                } while (now.first <= before.first || now.second <= before.second)
            }
        }
        fun cameraActive(): Boolean = evaluate(recipient,
            "window.fixtureCameraTrack?.readyState === 'live' && window.fixturePeer.getSenders().some(s => s.track?.kind === 'video')") == "true"

        assertTrue(lock.enroll(pin))
        try {
            withTimeout(10_000) {
                while (ongoingCallNotification()?.actions?.none { it.title.toString() == "Mute" } != false) delay(100)
            }
            val notice = requireNotNull(ongoingCallNotification())
            assertTrue(notice.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
            assertEquals("Vellivex call", notice.extras.getCharSequence(Notification.EXTRA_TITLE))
            assertEquals(listOf("Mute", "End call"), notice.actions.map { it.title.toString() })
            val muteAction = notice.actions.single { it.title.toString() == "Mute" }.actionIntent
            if (video) assertTrue(cameraActive())
            assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            compose.waitUntil(12_000) { scenario.state == Lifecycle.State.CREATED }
            proveAudio()
            if (video) assertEquals("The original physical camera track must stop when Messenger leaves the screen",
                "\"ended\"", evaluate(recipient, "window.fixtureCameraTrack.readyState"))
            shell("input keyevent KEYCODE_SLEEP")
            withTimeout(10_000) { while (manager.isInteractive) delay(100) }
            proveAudio()
            mark("two-way audio advances at Home and while the screen is off")
            muteAction.send()
            withTimeout(10_000) {
                while (app.calls.current?.muted != true ||
                    ongoingCallNotification()?.actions?.singleOrNull()?.title?.toString() != "End call" ||
                    evaluate(recipient, "window.fixturePeer.getSenders().find(s => s.track?.kind === 'audio')?.track.enabled") != "false")
                    delay(100)
            }
            muteAction.send()
            delay(500)
            assertFalse(manager.isInteractive)
            assertTrue(app.calls.current?.muted == true)
            assertEquals("false", evaluate(recipient,
                "window.fixturePeer.getSenders().find(s => s.track?.kind === 'audio')?.track.enabled"))
            mark("ongoing notification muted during sleep, duplicate action could not reopen the microphone")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            withTimeout(10_000) { while (!manager.isInteractive || context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) delay(100) }
            shell("am start -n ${context.packageName}/com.vellivex.messenger.MainActivity")
            awaitText("Messenger is locked")
            compose.onNodeWithText("End call").assertDoesNotExist()
            if (video) assertFalse(cameraActive())
            assertTrue(app.calls.current?.muted == true)
            unlock(pin)
            awaitText("Unmute")
            compose.onNodeWithText("Unmute").performClick()
            awaitText("Mute")
            compose.onNodeWithText("Mute").performClick()
            awaitText("Unmute")
            withTimeout(5000) {
                while (evaluate(recipient, "window.fixturePeer.getSenders().find(s => s.track?.kind === 'audio')?.track.enabled") != "false") delay(100)
            }
            compose.onNodeWithText("Unmute").performClick()
            awaitText("Mute")
            if (video) {
                awaitText("Camera on")
                assertFalse(cameraActive())
                evaluate(peer, "window.inspectFixtureMedia(true)")
                val frames = evaluate(peer, "window.fixtureVideoRx || 0").toLong()
                compose.onNodeWithText("Camera on").performClick()
                withTimeout(20_000) {
                    while (true) {
                        delay(250)
                        evaluate(peer, "window.inspectFixtureMedia(true)")
                        if (cameraActive() && evaluate(peer, "window.fixtureVideoRx || 0").toLong() > frames) break
                    }
                }
                mark("camera released while locked and new frames received only after explicit Camera on")
            } else {
                assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                compose.waitUntil(12_000) { scenario.state == Lifecycle.State.CREATED }
                requireNotNull(ongoingCallNotification()).actions.single { it.title.toString() == "End call" }.actionIntent.send()
                withTimeout(10_000) { while (ongoingCallNotification() != null || app.calls.current != null) delay(100) }
                shell("am start -n ${context.packageName}/com.vellivex.messenger.MainActivity")
                unlock(pin)
                awaitText("Messages")
                mark("foreground service and media stopped using notification End while Messenger remained locked")
            }
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            assertTrue(lock.disable(pin))
        }
    }

    @Test fun notificationAnswerWaitsForPinAndDeclineEndsTheCall() = backgroundAdmission(tapRow = false)
    @Test fun notificationRowOpensRingingScreenAndAnswerRespectsPin() = backgroundAdmission(tapRow = true)

    @Test fun notificationAnswerWithOptInKeepsMessengerLocked() = runBlocking<Unit> {
        grant(Manifest.permission.POST_NOTIFICATIONS)
        grant(Manifest.permission.RECORD_AUDIO)
        withAccounts { pair ->
            val lock = app.emergency.lock
            val pin = "482619"
            assertTrue(lock.enroll(pin))
            try {
                assertFalse(lock.allowCallAnswer)
                assertTrue(lock.setAllowCallAnswer(pin, true))
                assertTrue(lock.allowCallAnswer)
                val preferences = app.alertPreferences
                assertFalse(preferences.discoverNetworks)
                assertTrue(preferences.setDiscoverNetworks(true))
                assertTrue(MessengerAlertPreferences(context).discoverNetworks)
                assertTrue(preferences.setRelayOnly(true))
                assertFalse(preferences.reduceCallVideo)
                assertTrue(preferences.setReduceCallVideo(true))
                assertTrue(MessengerAlertPreferences(context).reduceCallVideo)
                assertTrue(preferences.relayOnly)
                assertTrue(preferences.setReduceCallVideo(false))
                assertFalse(MessengerAlertPreferences(context).reduceCallVideo)
                assertTrue(preferences.relayOnly)
                assertFalse(preferences.discoverNetworks)
                assertFalse(preferences.setDiscoverNetworks(true))
                assertTrue(preferences.setRelayOnly(false))
                assertFalse(preferences.discoverNetworks)
                assertTrue(preferences.setDiscoverNetworks(true))
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    // No Messenger unlock anywhere in this scenario. Only Android is unlocked.
                    awaitPinWindow()
                    scenario.onActivity { assertTrue(MessengerBackgroundSyncService.start(it)) }
                    withTimeout(10_000) { MessengerBackgroundSyncService.running.first { it } }
                    assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                    compose.waitUntil(12_000) { scenario.state == Lifecycle.State.CREATED }
                    sleepDisplay()
                    wakeDisplay()
                    val invite = pair.ring(false)
                    val cipher = MessengerCallCipher(invite, pair.callerId)
                    try {
                        val card = awaitNotification()
                        assertPrivateCall(card, pair, invite)
                        assertNull("Receiving a notification cannot answer it", app.calls.current)
                        assertTrue(callScreenUnlocked(context))
                        chooseCallAction(card, answer = true, allowAlreadyVisibleCard = false)
                        awaitText("End call")
                        compose.onNodeWithText("Chats stay locked").assertIsDisplayed()
                        assertTrue(invite.callId == app.calls.current?.invite?.callId)
                        assertTrue("Notification answer honours the saved network choice", app.calls.current?.allowStun == true)
                        assertNoChatDetails(pair, invite)
                        awaitPeerSignal(pair, invite, cipher, 0, "accept")
                        assertTrue(lock.enabled)
                        assertNull(pair.recipient.state.value.selectedRoomId)
                        assertNoChatDetails(pair, invite)
                        val ongoing = requireNotNull(ongoingCallNotification())
                        assertEquals("Vellivex call", ongoing.extras.getCharSequence(Notification.EXTRA_TITLE))
                        assertEquals("End call", ongoing.actions.single().title.toString())
                        compose.onNodeWithText("End call").performClick()
                        awaitCallClosed()
                        awaitPinWindow()
                        compose.onNodeWithTag("app_lock_pin").assertIsDisplayed()
                        compose.onNodeWithTag("app_lock_submit").assertIsNotEnabled()
                        assertNoChatDetails(pair, invite)
                        withTimeout(15_000) {
                            while (app.calls.current != null || ongoingCallNotification() != null || callNotification() != null) delay(100)
                            while (!withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, 1).getBoolean("ended") }) delay(250)
                        }
                        mark("notification answer accepted a verified call with no Messenger unlock and returned to PIN")
                    } finally {
                        cipher.close()
                        withContext(Dispatchers.Main) { app.calls.end() }
                        runCatching { withContext(Dispatchers.IO) { pair.relay.end(invite.callId) } }
                    }
                }
            } finally {
                app.alertPreferences.setDiscoverNetworks(false)
                wakeDisplay()
                MessengerBackgroundSyncService.stop(context)
                assertTrue(lock.disable(pin))
            }
        }
    }

    private fun assertNoChatDetails(pair: CallPair, invite: MessengerCallInvite) {
        compose.onNodeWithTag("pre_call_setup").assertDoesNotExist()
        compose.onNodeWithTag("pre_call_editor").assertDoesNotExist()
        val title = pair.recipient.state.value.rooms.single { it.id == pair.room }.title
        val hidden = listOf(pair.callerId, pair.calleeId, pair.room, title, invite.secret, invite.callId)
        for (value in hidden.filter { it.isNotBlank() }) {
            val matches = hasText(value, substring = true) or hasContentDescription(value, substring = true)
            assertTrue("The locked call revealed private account or invitation details",
                compose.onAllNodes(matches, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
        for (value in listOf("Messages", "Write a message", "Incoming voice call", "Answer")) {
            compose.onNodeWithText(value).assertDoesNotExist()
        }
    }

    private suspend fun sleepDisplay() {
        shell("input keyevent KEYCODE_SLEEP")
        val power = context.getSystemService(PowerManager::class.java)
        withTimeout(10_000) { while (power.isInteractive) delay(100) }
    }

    private suspend fun wakeDisplay() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        withTimeout(10_000) { while (!callScreenUnlocked(context)) delay(100) }
    }

    // Validate the authenticated direction and sequence without printing any SDP or call identifiers.
    private suspend fun awaitPeerSignal(pair: CallPair, invite: MessengerCallInvite, cipher: MessengerCallCipher,
        after: Int, expected: String): String = withTimeout(35_000) {
        var signal: String? = null
        while (signal == null) {
            val result = withContext(Dispatchers.IO) { pair.relay.poll(invite.callId, after) }
            check(!result.getBoolean("ended")) { "Call ended before $expected" }
            val event = result.getJSONArray("events").optJSONObject(0)
            if (event == null) delay(250) else {
                assertEquals(after + 1, event.getInt("seq"))
                signal = cipher.open(event.getString("data"))
                assertEquals(expected, JSONObject(signal).getString("type"))
            }
        }
        requireNotNull(signal)
    }

    private fun backgroundAdmission(tapRow: Boolean) = runBlocking<Unit> {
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
                    if (!tapRow) inspectStatusNotification()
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
                        val retired = mutableListOf<CapturedCallCard>()
                        if (tapRow) {
                            retired += openNotificationRow(first, declined)
                            compose.onNodeWithText("Decline").performClick()
                        } else chooseCallAction(first, answer = false, allowAlreadyVisibleCard = true)
                        withTimeout(15_000) { while (!withContext(Dispatchers.IO) { pair.relay.poll(declined.callId, 0).getBoolean("ended") }) delay(100) }
                        withTimeout(10_000) { while (callNotification() != null) delay(100) }
                        if (tapRow) {
                            retired.single().assertRejected()
                            assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                            val cancelled = pair.ring(false)
                            val cancelledRow = awaitNotification()
                            assertPrivateCall(cancelledRow, pair, cancelled)
                            retired += openNotificationRow(cancelledRow, cancelled)
                            withContext(Dispatchers.IO) { pair.relay.end(cancelled.callId) }
                            withTimeout(15_000) {
                                app.repository.incomingCall.first { it == null }
                                while (callNotification() != null ||
                                    MessengerCallNotifications.ringingCallId(retired.last().ring) != null) delay(100)
                            }
                            retired.last().assertRejected()
                        }
                        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                        val answered = pair.ring(false)
                        val second = awaitNotification()
                        assertPrivateCall(second, pair, answered)
                        val answeringCard = if (tapRow) {
                            val card = openNotificationRow(second, answered)
                            val refreshed = MessengerCallNotifications.notification(context, answered)
                            assertEquals("Refreshing an invite keeps its open card valid", second.contentIntent, refreshed.contentIntent)
                            retired.forEach {
                                it.assertRejected()
                                it.assertSystemActionsCancelled()
                            }
                            compose.onNodeWithText("Answer").performClick()
                            card
                        } else {
                            chooseCallAction(second, answer = true, allowAlreadyVisibleCard = false)
                            null
                        }
                        awaitText("Messenger is locked")
                        if (answeringCard != null) {
                            MessengerCallNotifications.notification(context, answered)
                            answeringCard.assertRejected()
                        }
                        // The denied-full-screen run exercises keyboard Done. The normal
                        // row and shade runs still use the first available Unlock tap.
                        val viaKeyboard = tapRow && InstrumentationRegistry.getArguments()
                            .getString("messengerDenyFullScreen") == "true"
                        if (viaKeyboard) {
                            awaitPinWindow()
                            val field = compose.onNodeWithTag("app_lock_pin").performClick()
                            field.performTextReplacement(pin.dropLast(1))
                            field.performImeAction()
                            compose.onNodeWithTag("app_lock_submit").assertIsNotEnabled()
                            compose.onNodeWithText("Incorrect PIN. Try again.").assertDoesNotExist()
                            compose.onNodeWithText("Messenger is locked").assertExists()
                        }
                        assertTrue("A locked call must not start a media session", app.calls.current == null)
                        compose.onNodeWithText("End call").assertDoesNotExist()
                        val before = withContext(Dispatchers.IO) { pair.relay.poll(answered.callId, 0) }
                        assertFalse(before.getBoolean("ended"))
                        assertEquals("No microphone or acceptance before the app PIN", 0, before.getJSONArray("events").length())
                        unlock(pin, viaKeyboard)
                        try {
                            awaitText("End call")
                            assertTrue("The original call must answer", app.calls.current?.invite?.callId == answered.callId)
                            mark(if (viaKeyboard) "Call answered by keyboard Done" else "Call answered by one Unlock tap")
                        } catch (failure: AssertionError) {
                            val after = withContext(Dispatchers.IO) { pair.relay.poll(answered.callId, 0) }
                            throw AssertionError("${failure.message}; " +
                                "inviteUnexpired=${answered.expiresAt > System.currentTimeMillis()}, " +
                                "stillRinging=${app.repository.incomingCall.value?.callId == answered.callId}, " +
                                "active=${app.calls.current?.invite?.callId == answered.callId}, " +
                                "relayEnded=${after.getBoolean("ended")}, eventCount=${after.getJSONArray("events").length()}", failure)
                        }
                        val cipher = MessengerCallCipher(answered, pair.callerId)
                        try {
                            withTimeout(25_000) {
                                while (true) {
                                    compose.mainClock.advanceTimeBy(700)
                                    compose.waitForIdle()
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

    private fun mark(stage: String) {
        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("messengerCallTestStage", stage) })
    }

    private fun awaitCallClosed() {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            compose.mainClock.advanceTimeBy(700)
            compose.waitForIdle()
            if (!hasTextOnScreen("End call")) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Call dialog still visible after hangup")
    }

    private fun pinWindowReady(): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return power.isInteractive && !keyguard.isKeyguardLocked && compose.runOnUiThread {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()?.hasWindowFocus() == true
        }
    }

    private fun awaitPinWindow() {
        awaitText("Messenger is locked")
        // A visible lock screen can precede Android returning window focus.
        compose.waitUntil(10_000) { pinWindowReady() }
    }

    private fun unlock(pin: String, viaKeyboard: Boolean = false) {
        awaitPinWindow()
        val field = compose.onNodeWithTag("app_lock_pin").performClick()
        field.performTextReplacement(pin)
        compose.waitUntil(10_000) {
            pinWindowReady() && compose.onAllNodes(hasTestTag("app_lock_submit") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        // Do not wait for keyboard animation, scroll the target into view or retry.
        if (viaKeyboard) field.performImeAction()
        else compose.onNodeWithTag("app_lock_submit").assertIsDisplayed().performClick()
    }

    private fun grant(permission: String) = instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
    private fun awaitText(value: String) {
        try {
            compose.waitUntil(20_000) { hasTextOnScreen(value) }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            val labels = listOf("Messages", "Messenger is locked", "Answer", "Decline", "End call", "Answering…",
                "Connected", "This call has ended.", "Incoming Vellivex voice call", "Incoming voice call", "Incoming video call")
            throw AssertionError("Did not reach $value; visible call controls=${labels.filter(::hasTextOnScreen)}", error)
        }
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
        if (InstrumentationRegistry.getArguments().getString("messengerDenyFullScreen") == "true") {
            check(android.os.Build.VERSION.SDK_INT >= 34)
            assertFalse(context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent())
            assertNull("Android must remove the full-screen action when special access is denied", notification.fullScreenIntent)
            assertNotNull("The Android incoming-call row must still open the ringing screen", notification.contentIntent)
        }
        for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)) {
            val value = notification.extras.getCharSequence(key)?.toString().orEmpty()
            assertFalse(value.contains(pair.callerId) || value.contains(pair.room) || value.contains(invite.secret))
        }
    }

    private fun inspectStatusNotification() {
        shell("cmd statusbar expand-notifications")
        try {
            val until = SystemClock.elapsedRealtime() + 4_000
            while (SystemClock.elapsedRealtime() < until) {
                if (instrumentation.uiAutomation.windows.mapNotNull { it.root }.any {
                    findLabel(it, "Vellivex background alerts") != null
                }) {
                    android.util.Log.i("MessengerCallTest", "Control: ordinary background notification visible in Android shade.")
                    return
                }
                SystemClock.sleep(200)
            }
            android.util.Log.i("MessengerCallTest", "Control: ordinary notification not visible to shade accessibility.")
        } finally { shell("cmd statusbar collapse") }
    }

    private class CapturedCallCard(val notification: Notification, val ring: Intent, val answer: Intent, val decline: Intent) {
        fun assertRejected() {
            assertTrue("A retired card still identifies a ringing call", MessengerCallNotifications.ringingCallId(ring) == null)
            assertTrue("A retired card can still request Answer", MessengerCallNotifications.answerRequest(answer) == null)
            assertTrue("A retired card can still request Decline", MessengerCallNotifications.declineRequest(decline) == null)
        }

        fun assertSystemActionsCancelled() {
            val actions = listOf(notification.contentIntent,
                notification.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java),
                notification.extras.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java))
            for (action in actions) {
                val handle = requireNotNull(action)
                assertThrows("Android must cancel handles from an earlier call", PendingIntent.CanceledException::class.java) {
                    handle.send()
                }
            }
        }
    }

    /** Dispatch the system-managed row and capture the actions derived from the actual activity intent. */
    private fun openNotificationRow(notification: Notification, invite: MessengerCallInvite): CapturedCallCard {
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.START_ACTIVITIES_FROM_BACKGROUND")
        try {
            val options = ActivityOptions.makeBasic()
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }
            requireNotNull(notification.contentIntent).send(context, 0, null, null, null, null, options.toBundle())
        } finally { automation.dropShellPermissionIdentity() }
        awaitText("Incoming Vellivex voice call")
        var delivered: Intent? = null
        compose.waitUntil(10_000) {
            delivered = compose.runOnUiThread {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MessengerRingingActivity>()
                    .firstOrNull { MessengerCallNotifications.ringingCallId(it.intent) == invite.callId }
                    ?.let { Intent(it.intent) }
            }
            delivered != null
        }
        val ring = requireNotNull(delivered)
        return CapturedCallCard(notification, ring, requireNotNull(MessengerCallNotifications.answerFromRinging(context, ring)),
            requireNotNull(MessengerCallNotifications.declineFromRinging(context, ring)))
    }

    private fun allowMicrophone() {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) {
            val window = instrumentation.uiAutomation.rootInActiveWindow
            if (window?.packageName?.toString()?.endsWith(".permissioncontroller") == true &&
                findLabel(window, "While using the app")?.let(::click) == true) return
            SystemClock.sleep(150)
        }
        fail("Android's microphone permission prompt did not offer While using the app")
    }

    private fun chooseCallAction(notification: Notification, answer: Boolean, allowAlreadyVisibleCard: Boolean) {
        val automation = instrumentation.uiAutomation
        val original = automation.serviceInfo
        val originalFlags = original.flags
        original.flags = original.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = original
        val label = if (answer) "Answer" else "Decline"
        val key = if (answer) Notification.EXTRA_ANSWER_INTENT else Notification.EXTRA_DECLINE_INTENT
        val registered = requireNotNull(notification.extras.getParcelable(key, PendingIntent::class.java))
        val actionLabel = requireNotNull(notification.actions.firstOrNull { it.actionIntent == registered }).title.toString()
        val end = SystemClock.elapsedRealtime() + 20_000
        val shade = MessengerTestNotificationShade(SystemClock.elapsedRealtime())
        var shadeAt = 0L
        var expanded = false
        var openedRow = false
        var packageNames = emptySet<String>()
        var diagnostics = emptySet<String>()
        var rowIds = emptySet<String>()
        try {
            while (SystemClock.elapsedRealtime() < end) {
                val roots = (automation.windows.mapNotNull { it.root } + listOfNotNull(automation.rootInActiveWindow)).distinct()
                packageNames = roots.mapNotNull { it.packageName?.toString() }.toSet()
                if (allowAlreadyVisibleCard || openedRow) {
                    val card = roots.firstOrNull { it.packageName == context.packageName &&
                        findLabel(it, "Incoming Vellivex voice call") != null }
                    if (card != null && findLabel(card, label)?.let(::click) == true) {
                        android.util.Log.i("MessengerCallTest", "Pressed $label on Vellivex ringing screen.")
                        return
                    }
                }
                if (shadeAt == 0L) {
                    // An API 35 guest may already be showing an expanded heads-up notification.
                    // Opening the actual shade also covers a collapsed or sleeping presentation.
                    assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
                    shell("cmd statusbar expand-notifications")
                    shadeAt = SystemClock.elapsedRealtime()
                }
                val shadeRoots = roots.filter { it.packageName?.toString() in setOf("com.android.systemui", "android") }
                val labels = listOf("Vellivex", "Incoming", "Background alerts", "Call", "Expand", "Answer", "Decline",
                    "Notifications", "No notifications", "Silent", "Quick Settings", "Connected", "Android Setup", "Manage")
                diagnostics = labels.filterTo(mutableSetOf()) { target ->
                    shadeRoots.any { it.findAccessibilityNodeInfosByText(target).any { node -> node.isVisibleToUser } }
                }
                rowIds = shadeRoots.flatMap { root ->
                    val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
                    val ids = mutableSetOf<String>()
                    queue.add(root)
                    var visited = 0
                    while (queue.isNotEmpty() && visited++ < 300) {
                        val node = queue.remove()
                        node.viewIdResourceName?.let { id ->
                            if (node.isVisibleToUser && listOf("notif", "shade", "qs_", "call").any { part -> id.contains(part, true) }) ids += id
                        }
                        for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
                    }
                    ids
                }.toSet()
                if (shade.tapCallAction(shadeRoots, label, automation)) {
                    android.util.Log.i("MessengerCallTest", "Tapped the visible $label button on the Android call notification.")
                    return
                }
                for (root in shadeRoots) {
                    if (findLabel(root, actionLabel)?.let(::click) == true) {
                        android.util.Log.i("MessengerCallTest", "Pressed $label in Android notification shade.")
                        return
                    }
                    val title = findLabel(root, "Vellivex caller") ?: continue
                    var row: AccessibilityNodeInfo? = title
                    while (row != null) {
                        if (row.viewIdResourceName?.substringAfterLast('/') == "expandableNotificationRow" ||
                            row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND }) break
                        row = row.parent
                    }
                    if (!expanded) {
                        expanded = row?.performAction(AccessibilityNodeInfo.ACTION_EXPAND) == true ||
                            row?.findAccessibilityNodeInfosByViewId("android:id/expand_button")?.any(::click) == true
                    }
                    if (!openedRow && SystemClock.elapsedRealtime() - shadeAt > 4_000 && click(title)) {
                        openedRow = true
                    }
                }
                shade.reveal(shadeRoots)
                SystemClock.sleep(200)
            }
            shade.saveSyntheticFailure(context, automation)
        } finally {
            original.flags = originalFlags
            automation.serviceInfo = original
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val stillRinging = app.repository.incomingCall.value != null
        val power = context.getSystemService(PowerManager::class.java)
        val status = manager.activeNotifications.any { it.notification.category == Notification.CATEGORY_SERVICE }
        val provisioning = android.provider.Settings.Global.getInt(context.contentResolver, "device_provisioned", -1)
        val setup = android.provider.Settings.Secure.getInt(context.contentResolver, "user_setup_complete", -1)
        fail("No $label button on the ringing card or System UI; provisioned=$provisioning setup=$setup running=$stillRinging " +
            "callPosted=${callNotification() != null} servicePosted=$status importance=${manager.getNotificationChannel(notification.channelId)?.importance} " +
            "interactive=${power.isInteractive} interruption=${manager.currentInterruptionFilter} shade=$shadeAt, expanded=$expanded, " +
            "rowOpened=$openedRow, fullscreen=${notification.fullScreenIntent != null}, observedPackages=$packageNames, labels=$diagnostics, rowIds=$rowIds, visibleRows=${shade.summary}")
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

    private fun hasTextOnScreen(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun checkFullscreenVideo(web: WebView) {
        instrumentation.runOnMainSync {
            val window = web.rootView
            assertTrue("Video should fill the call window", web.width >= window.width * .95 &&
                web.height >= window.height * .90)
        }
        assertEquals("The remote feed fills the screen and self view stays live while minimised", "true", evaluate(web, """
            (() => {
                const local = document.getElementById('local');
                const track = local.srcObject?.getVideoTracks()[0];
                const remote = document.getElementById('picture');
                const box = remote.getBoundingClientRect();
                const tile = document.getElementById('self-view');
                const toggle = document.getElementById('toggle-self-view');
                const live = () => track && track.readyState === 'live' && track.enabled &&
                    local.srcObject.getVideoTracks()[0] === track;
                if (!live() || tile.hidden || box.width < innerWidth - 1 || box.height < innerHeight - 1 ||
                    getComputedStyle(remote).objectFit !== 'cover') return false;
                const before = tile.getBoundingClientRect();
                document.getElementById('move-self-view').click();
                const after = tile.getBoundingClientRect();
                if (before.left === after.left && before.top === after.top) return false;
                toggle.click();
                if (!tile.classList.contains('minimised') || tile.offsetWidth !== 48 || !live()) return false;
                toggle.click();
                return !tile.classList.contains('minimised') && tile.offsetWidth === before.width && live();
            })()
        """.trimIndent()))
        evaluate(web, "document.getElementById('picture').click()")
        awaitText("Show controls")
        compose.onNodeWithText("Show controls").performClick()
        awaitText("Camera off")
        compose.onNodeWithText("More").performClick()
        awaitText("Hide controls")
        compose.onNodeWithText("Hide controls").performClick()
        awaitText("Show controls")
        evaluate(web, "document.getElementById('picture').click()")
        awaitText("End call")
        assertEquals("true", evaluate(web, "document.getElementById('local').srcObject.getVideoTracks()[0].readyState === 'live'"))
        mark("full-window video, preview movement, minimise, restore and controls retained the live camera")
    }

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
            compose.mainClock.advanceTimeBy(100)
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
                window.fixtureCameraRequests = 0;
                navigator.mediaDevices.getUserMedia = async function(...args) {
                    if (args[0]?.video) window.fixtureCameraRequests++;
                    window.fixtureCapture = 'requesting';
                    const stream = await mic(...args);
                    window.fixtureCapture = 'live';
                    if (stream.getVideoTracks().length) window.fixtureCameraTrack = stream.getVideoTracks()[0];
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
