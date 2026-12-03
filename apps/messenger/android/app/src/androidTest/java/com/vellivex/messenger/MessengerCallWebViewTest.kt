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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class MessengerCallWebViewTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val mic = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    /** Two separate WebRTC engines exchange authenticated SDP, then each must receive actual audio RTP. */
    @Test fun acceptedVoiceCallExchangesMediaAndReleasesBothMicrophones() {
        val problem = AtomicReference<String?>(null)
        val clients = List(2) { index -> MessengerCallWebView(false, {}, { reason ->
            problem.compareAndSet(null, "peer $index: $reason")
        }) }
        val views = arrayOfNulls<WebView>(2)
        compose.setContent {
            Column {
                clients.forEachIndexed { index, client -> AndroidView(factory = { context ->
                    client.create(context).also { frame -> views[index] = frame.getChildAt(0) as WebView }
                }, modifier = Modifier.fillMaxWidth().height(120.dp)) }
            }
        }
        val invite = newMessengerCallInvite("!call:test", "@one:test", "@two:test", false)
        val ciphers = listOf(MessengerCallCipher(invite,invite.caller), MessengerCallCipher(invite,invite.callee))
        try {
            runBlocking { withTimeout(20_000) { clients.forEach { it.ready.await() } } }
            for (view in views) {
                val web = requireNotNull(view)
                check(js(web,"window.isSecureContext && typeof navigator.mediaDevices?.getUserMedia === 'function' && typeof RTCPeerConnection === 'function'")=="true") {
                    "Android WebView lacks a secure WebRTC capture API: ${captureEvidence(views)}"
                }
                js(web, """
                (() => {
                    const Native = RTCPeerConnection;
                    window.RTCPeerConnection = class extends Native {
                        constructor(...args) { super(...args); window.testConnection = this; }
                    };
                    const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                    navigator.mediaDevices.getUserMedia = async (...args) => {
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
            compose.runOnUiThread { clients[0].start(true,false) }
            assertEquals("false",js(requireNotNull(views[0]),"Boolean(window.testTracks || window.testConnection)"))
            compose.runOnUiThread { clients[1].start(false,false) }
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
                                    }); Boolean(window.receivedAudio)
                                """.trimIndent()) == "true"
                            }) break
                        delay(150)
                    }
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
