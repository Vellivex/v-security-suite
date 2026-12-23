package com.vellivex.messenger

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class MessengerCallWebViewTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val mic = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    /** Two separate WebRTC engines exchange authenticated SDP, then each must receive actual audio RTP. */
    @Test fun acceptedVoiceCallExchangesMediaAndReleasesBothMicrophones() = exerciseCall(false)

    @Test fun recipientOnlyAudioLossRecoversWithMuteAndCameraFreeAnswerIntact() = exerciseCall(true)

    @Test fun packagedWorkerMustBePresentAndPinned() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val script = assets.open(CALL_FRAME_BUNDLE).use(::callFrameWorkerSource)
        assertTrue(script.decodeToString().startsWith("window.VellivexFrameSource='"))
        assertTrue(runCatching { callFrameWorkerSource(ByteArray(128).inputStream()) }.isFailure)
    }

    @Test fun relayCheckRunsFromPackagedAssetsAndReleasesTheRenderer() {
        val host = AtomicReference<android.widget.FrameLayout>()
        compose.setContent {
            AndroidView(factory = { android.widget.FrameLayout(it).also { frame -> host.set(frame) } },
                modifier = Modifier.fillMaxWidth().height(20.dp))
        }
        compose.waitForIdle()
        // An empty fixture cannot send any traffic or request media permissions.
        val frame = checkNotNull(host.get())
        val failed = kotlinx.coroutines.runBlocking {
            withTimeout(12_000) { runRelayAudioCheck(frame, JSONObject(), { true }, { }) }
        }
        assertEquals(RelayCheck.NoRelay, failed)
        compose.runOnIdle { assertEquals(0, frame.childCount) }
        val stopped = kotlinx.coroutines.runBlocking {
            runRelayAudioCheck(frame, JSONObject(), { false }, { })
        }
        assertEquals(RelayCheck.Stopped, stopped)
        compose.runOnIdle { assertEquals(0, frame.childCount) }
    }

    private fun exerciseCall(recover: Boolean) {
        val problem = AtomicReference<String?>(null)
        val stages = List(2) { CopyOnWriteArrayList<String>() }
        val playback = List(2) { AtomicReference(false) }
        val clients = List(2) { index -> MessengerCallWebView(video = recover,
            onStatus = { stages[index].add(it) },
            onPlaybackPaused = { playback[index].set(it) },
            onFailure = { reason -> problem.compareAndSet(null, "peer $index: $reason") },
            audioOnly = recover && index == 1) }
        val views = arrayOfNulls<WebView>(2)
        compose.setContent {
            Column {
                clients.forEachIndexed { index, client -> AndroidView(factory = { context ->
                    client.create(context).also { frame -> views[index] = frame.getChildAt(0) as WebView }
                }, modifier = Modifier.fillMaxWidth().height(120.dp)) }
            }
        }
        val invite = newMessengerCallInvite("!call:test", "@one:test", "@two:test", recover)
        val ciphers = listOf(MessengerCallCipher(invite,invite.caller), MessengerCallCipher(invite,invite.callee))
        try {
            runBlocking { withTimeout(20_000) { clients.forEach { it.ready.await() } } }
            for (view in views) {
                val web = requireNotNull(view)
                check(js(web,"window.isSecureContext && typeof navigator.mediaDevices?.getUserMedia === 'function' && " +
                    "typeof RTCPeerConnection === 'function' && typeof VellivexMedia === 'function' && " +
                    "typeof RTCRtpSender.prototype.createEncodedStreams === 'function' && " +
                    "typeof RTCRtpReceiver.prototype.createEncodedStreams === 'function'")=="true") {
                    "Android WebView lacks protected WebRTC media support: ${captureEvidence(views)}"
                }
                js(web, """
                (() => {
                    const Native = RTCPeerConnection;
                    window.RTCPeerConnection = class extends Native {
                        constructor(...args) { super(...args); window.testConnection = this; }
                    };
                    const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                    window.captures = 0;
                    window.cameraRequests = 0;
                    navigator.mediaDevices.getUserMedia = async (...args) => {
                        window.captures++;
                        if (args[0]?.video) window.cameraRequests++;
                        window.captureState = 'requesting';
                        try {
                            const stream = await get(...args);
                            window.captureState = 'acquired';
                            window.testTracks = stream.getTracks();
                            return stream;
                        } catch (error) {
                            const known = ['NotAllowedError','NotFoundError','NotReadableError','AbortError','TypeError',
                                'InvalidStateError','SecurityError','OverconstrainedError'];
                            window.captureState = known.includes(error.name) ? error.name : 'captureError';
                            throw error;
                        }
                    };
                })()
                """.trimIndent())
            }
            compose.runOnUiThread {
                // Negotiate a video slot without requesting a physical camera on either side.
                if (recover) clients[0].camera(false)
                clients[0].start(true,false,invite)
            }
            assertEquals("false",js(requireNotNull(views[0]),"Boolean(window.testTracks || window.testConnection)"))
            compose.runOnUiThread { clients[1].start(false,false,invite) }
            runBlocking {
                withTimeout(65_000) {
                    while (true) {
                        check(problem.get() == null) { "Android WebRTC failed: ${problem.get()} ${captureEvidence(views)}" }
                        for (sender in clients.indices) {
                            val receiver = 1-sender
                            val message = clients[sender].outgoing.tryReceive().getOrNull() ?: continue
                            val plain = ciphers[receiver].open(ciphers[sender].seal(message))
                            // Signalling resumes on a network worker in the app. The WebView must marshal this offer/answer.
                            withContext(Dispatchers.IO) { clients[receiver].receive(plain) }
                        }
                        if (views.all { view ->
                                js(requireNotNull(view), """
                                    if (window.testConnection) window.testConnection.getStats().then(stats => {
                                      window.receivedAudio = Array.from(stats.values()).some(r =>
                                        r.type === 'inbound-rtp' && r.kind === 'audio' && r.bytesReceived > 0 && r.packetsReceived > 0);
                                    });
                                    (() => {
                                        const audio = document.getElementById('remote');
                                        const picture = document.getElementById('picture');
                                        return Boolean(window.receivedAudio && audio.tagName === 'AUDIO' &&
                                            !audio.paused && !audio.muted && audio.srcObject?.getTracks().length === 1 &&
                                            audio.srcObject.getAudioTracks()[0]?.readyState === 'live' &&
                                            picture.muted && !picture.srcObject?.getAudioTracks().length);
                                    })()
                                """.trimIndent()) == "true"
                            }) break
                        delay(150)
                    }
                }
                if (recover) exerciseRecipientRecovery(clients, ciphers, views.map { requireNotNull(it) }, stages, problem)
                else withTimeout(12_000) {
                    while (stages.any { it.lastOrNull() != "connected" }) delay(100)
                    val receiver = requireNotNull(views[1])
                    clients[1].mute(true)
                    js(receiver, """
                        window.beforePlayback = document.getElementById('remote').srcObject;
                        document.getElementById('remote').pause()
                    """.trimIndent())
                    while (!playback[1].get()) delay(100)
                    withContext(Dispatchers.Main) { clients[1].resumeAudio() }
                    while (playback[1].get()) delay(100)
                    assertEquals("true", js(receiver, """
                        !document.getElementById('remote').paused &&
                        document.getElementById('remote').srcObject === window.beforePlayback &&
                        window.testTracks.find(track => track.kind === 'audio').enabled === false &&
                        window.captures === 1
                    """.trimIndent()))
                }
            }
            for (view in views) {
                val web = requireNotNull(view)
                assertEquals("true",js(web,
                    "window.captureState==='acquired' && window.testTracks.some(t=>t.kind==='audio' && t.readyState==='live')"))
                assertEquals("true",js(web,
                    "window.callStop(); window.testTracks.every(t => t.readyState === 'ended')"))
            }
        } catch (error: TimeoutCancellationException) {
            throw AssertionError("Android WebRTC timed out. ${captureEvidence(views)}", error)
        } finally {
            compose.runOnUiThread { clients.forEach { it.close() } }
            ciphers.forEach { it.close() }
        }
    }

    private suspend fun exerciseRecipientRecovery(clients: List<MessengerCallWebView>, ciphers: List<MessengerCallCipher>,
        views: List<WebView>, stages: List<List<String>>, problem: AtomicReference<String?>) {
        val caller = views[0]
        val recipient = views[1]
        suspend fun awaitCondition(ready: () -> Boolean) {
            while (!ready()) {
                check(problem.get() == null) { "WebView failed during recovery: ${problem.get()}" }
                delay(100)
            }
        }
        suspend fun forwardRestart(index: Int, kind: String) {
            val receiver = 1 - index
            val plain = ciphers[receiver].open(ciphers[index].seal(clients[index].outgoing.receive()))
            val message = JSONObject(plain)
            assertEquals(kind, message.getString("type"))
            assertTrue(message.getBoolean("restart"))
            withContext(Dispatchers.IO) { clients[receiver].receive(plain) }
        }
        // Sample the actual RTP stream without exporting ICE candidates, SDP or media.
        suspend fun packets(web: WebView): Long {
            js(web, """
                window.packetCount = null;
                window.testConnection.getStats().then(stats => {
                    window.packetCount = Array.from(stats.values())
                        .filter(r => r.type === 'inbound-rtp' && r.kind === 'audio')
                        .reduce((sum, r) => sum + r.packetsReceived, 0);
                }); true
            """.trimIndent())
            awaitCondition { js(web, "Number.isFinite(window.packetCount)") == "true" }
            return js(web, "window.packetCount").toLong()
        }
        withTimeout(12_000) {
            awaitCondition { stages.all { it.lastOrNull() == "connected" } && clients.all { 0 in it.events.ready } }
            for (web in views) {
                js(web, """
                    (() => {
                        window.initialPeer = window.testConnection;
                        window.recoveryHints = [];
                        const send = RTCDataChannel.prototype.send;
                        RTCDataChannel.prototype.send = function(value) {
                            if (['stall','check','still'].includes(value)) window.recoveryHints.push(value);
                            return send.call(this, value);
                        };
                    })()
                """.trimIndent())
            }
            clients[1].mute(true)
            awaitCondition { js(recipient, "window.testTracks.find(t => t.kind === 'audio').enabled") == "false" }
        }
        withTimeout(24_000) {
            val before = packets(caller)
            // Stop one actual sender while its return path and control channel keep working.
            js(caller, """
                window.sending = window.testConnection.getSenders().find(s => s.track?.kind === 'audio');
                window.originalMic = window.sending.track;
                window.sending.replaceTrack(null).then(() => window.detached = true); true
            """.trimIndent())
            awaitCondition { js(caller, "window.detached === true") == "true" }
            // Drain packets already in flight before reporting a change on the answerer's side only.
            delay(700)
            repeat(2) { clients[1].networkChanged() }
            forwardRestart(0, "offer")
            forwardRestart(1, "answer")
            assertEquals("reconnecting", stages[1].last())
            assertEquals("true", js(caller, "window.recoveryHints.join(',') === 'check'"))
            assertEquals("true", js(recipient, "window.recoveryHints.join(',') === 'stall,still'"))
            assertTrue("Return audio stopped with the forward path", packets(caller) > before)
        }
        withTimeout(15_000) {
            val baseline = views.map { packets(it) }
            js(caller, "window.sending.replaceTrack(window.originalMic); true")
            awaitCondition { stages.all { "reconnecting" in it && it.lastOrNull() == "connected" } }
            for ((i, web) in views.withIndex()) {
                while (packets(web) <= baseline[i]) delay(150)
            }
            clients[1].camera(true)
            clients[1].switchCamera()
            assertEquals("false", js(recipient, "window.MessengerCall.canCaptureCamera()"))
            assertEquals("false", js(recipient, "window.testTracks.find(t => t.kind === 'audio').enabled"))
            for ((i, web) in views.withIndex()) {
                assertEquals("true", js(web, """
                    window.testConnection === window.initialPeer && window.captures === 1 &&
                    window.cameraRequests === 0 && window.testConnection.getSenders().every(s => s.track?.kind !== 'video')
                """.trimIndent()))
                assertTrue("Extra call signal after recovery", clients[i].outgoing.tryReceive().isFailure)
            }
            assertNull(problem.get())
        }
    }

    private fun captureEvidence(views: Array<WebView?>): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val routeGranted = context.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS) == PackageManager.PERMISSION_GRANTED
        val peers = views.map { view -> view?.let { js(it, """
            ({secure:window.isSecureContext, visible:document.visibilityState, capture:window.captureState || 'idle',
              peer:!!window.testConnection, ice:window.testConnection?.iceConnectionState || 'idle',
              signaling:window.testConnection?.signalingState || 'idle', tracks:window.testTracks?.length || 0})
        """.trimIndent()) } }
        return "WebView=${WebView.getCurrentWebViewPackage()?.versionName}, mic=$granted, route=$routeGranted, " +
            "inputs=${audio.getDevices(AudioManager.GET_DEVICES_INPUTS).size}, peers=$peers"
    }

    private fun js(view: WebView, code: String): String {
        val done = CountDownLatch(1)
        val result = AtomicReference("")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.evaluateJavascript(code) { value -> result.set(value); done.countDown() }
        }
        check(done.await(5,TimeUnit.SECONDS)) { "WebView did not respond" }
        return result.get()
    }
}
