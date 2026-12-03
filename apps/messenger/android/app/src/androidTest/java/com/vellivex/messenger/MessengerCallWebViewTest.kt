package com.vellivex.messenger

import android.Manifest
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
        val clients = List(2) { MessengerCallWebView(false, {}, { reason -> problem.set(reason) }) }
        val views = arrayOfNulls<WebView>(2)
        compose.setContent {
            Column {
                clients.forEachIndexed { index, client -> AndroidView(factory = { context ->
                    client.create(context).also { frame -> views[index] = frame.getChildAt(0) as WebView }
                }) }
            }
        }
        val invite = newMessengerCallInvite("!call:test", "@one:test", "@two:test", false)
        val ciphers = listOf(MessengerCallCipher(invite,invite.caller), MessengerCallCipher(invite,invite.callee))
        try {
            runBlocking { withTimeout(20_000) { clients.forEach { it.ready.await() } } }
            for (view in views) js(requireNotNull(view), """
                (() => {
                    const Native = RTCPeerConnection;
                    window.RTCPeerConnection = class extends Native {
                        constructor(...args) { super(...args); window.testConnection = this; }
                    };
                    const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                    navigator.mediaDevices.getUserMedia = async (...args) => {
                        const stream = await get(...args); window.testTracks = stream.getTracks(); return stream;
                    };
                })()
            """.trimIndent())
            compose.runOnUiThread { clients[0].start(true,false) }
            assertEquals("false",js(requireNotNull(views[0]),"Boolean(window.testTracks || window.testConnection)"))
            compose.runOnUiThread { clients[1].start(false,false) }
            runBlocking {
                withTimeout(65_000) {
                    while (true) {
                        check(problem.get() == null) { "Android WebRTC failed: ${problem.get()}" }
                        for (sender in clients.indices) {
                            val receiver = 1-sender
                            val message = clients[sender].outgoing.tryReceive().getOrNull() ?: continue
                            val plain = ciphers[receiver].open(ciphers[sender].seal(message))
                            withContext(Dispatchers.Main) { clients[receiver].receive(plain) }
                        }
                        if (views.all { view ->
                                js(requireNotNull(view), """
                                    if (window.testConnection) window.testConnection.getStats().then(stats => {
                                      window.receivedAudio = Array.from(stats.values()).some(r =>
                                        r.type === 'inbound-rtp' && r.kind === 'audio' && r.bytesReceived > 0);
                                    }); Boolean(window.receivedAudio)
                                """.trimIndent()) == "true"
                            }) break
                        delay(150)
                    }
                }
            }
            for (view in views) {
                assertEquals("true",js(requireNotNull(view),
                    "window.callStop(); window.testTracks.every(t => t.readyState === 'ended')"))
            }
        } finally {
            compose.runOnUiThread { clients.forEach { it.close() } }
            ciphers.forEach { it.close() }
        }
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
