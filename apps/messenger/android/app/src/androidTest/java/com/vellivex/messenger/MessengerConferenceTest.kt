package com.vellivex.messenger

import android.net.Uri
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class MessengerConferenceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun transportRequiresAuthenticatedDiscoveryWithTheAgreedCapacity() {
        val origin = "https://messenger.example.test"
        fun service(api: String = "matrixrtc-volatile-v1", limit: Int = 20, auth: String = origin, sfu: String = "wss://conference.example.test") =
            ConferenceService.parse(JSONObject().put("protocol", api).put("maxParticipants", limit)
                .put("serviceUrl", auth).put("sfuUrl", sfu), origin)
        assertTrue(requireNotNull(service()).volatileMembership)
        assertNull(service(api = "matrixrtc"))
        assertNull(service(api = "public"))
        assertNull(service(limit = 19))
        assertNull(service(limit = 21))
        assertNull(service(auth = "https://other.example.test"))
        assertNull(service(sfu = "ws://conference.example.test"))
        assertNull(service(sfu = "wss://name@conference.example.test"))
        assertNull(service(sfu = "wss://conference.example.test/path?token=example"))
    }

    @Test fun clearBroadcastKeysAndWildcardDevicesAreRejected() {
        fun envelope(devices: JSONObject, type: String = CONFERENCE_MEDIA_KEY) =
            JSONObject().put("type", type).put("messages", JSONObject().put("@alice:example.test", devices))
        val one = envelope(JSONObject().put("DEVICE", JSONObject()))
        assertEquals(setOf("@alice:example.test" to "DEVICE"), conferenceKeyTargets(one))
        assertNull(conferenceKeyTargets(envelope(JSONObject().put("*", JSONObject()))))
        assertNull(conferenceKeyTargets(envelope(JSONObject().put("DEVICE", JSONObject()), "m.room.message")))
        assertNull(conferenceKeyTargets(envelope(JSONObject())))
        assertNull(conferenceKeyTargets(envelope(JSONObject().apply { repeat(21) { put("D$it", JSONObject()) } })))
    }

    @Test fun packagedConferenceOpensInMessengerAndRequestsItsWidgetHandshake() {
        val ready = CountDownLatch(1)
        val failed = AtomicBoolean()
        val room = "!private:fixture.test"
        val account = "@tester:fixture.test"
        val widget = "vx-instrumentation"
        val parameters = Uri.Builder().appendQueryParameter("widgetId", widget).appendQueryParameter("parentUrl", CONFERENCE_ORIGIN)
            .appendQueryParameter("userId", account).appendQueryParameter("deviceId", "TEST").appendQueryParameter("roomId", room)
            .appendQueryParameter("baseUrl", "https://messenger.example.test").appendQueryParameter("intent", "start_call_voice")
            .appendQueryParameter("confineToRoom", "true").appendQueryParameter("allowIceFallback", "false")
            .appendQueryParameter("perParticipantE2EE", "true").build().encodedQuery
        val page = MessengerConferencePage(object : ConferenceWidgetHost {
            override val url = "$CONFERENCE_ENTRY#?$parameters"
            override val service = ConferenceService("https://messenger.example.test", "wss://conference.example.test")
            override val ownId = account
            override fun submit(raw: String): Boolean {
                val msg = JSONObject(raw)
                if (msg.optString("api") == "fromWidget" && msg.optString("widgetId") == widget &&
                    msg.optString("action") == "supported_api_versions") ready.countDown()
                return true
            }
        }, false, { false }, { failed.set(true) }, ConferenceMedia(MessengerVoiceEffect.Bright,false))
        val installed = AtomicReference<WebView>()
        try {
            compose.setContent { AndroidView(factory = { context -> page.create(context).also { installed.set(it); page.open() } },
                modifier = Modifier.fillMaxSize()) }
            assertTrue("Signed Element Call assets must reach the Android bridge", ready.await(30, TimeUnit.SECONDS))
            assertFalse(failed.get())
            val checkedIce = CountDownLatch(1)
            val iceIsPrivate = AtomicBoolean()
            compose.runOnUiThread {
                assertTrue(installed.get().url?.startsWith("$CONFERENCE_ENTRY#?") == true)
                assertTrue(installed.get().keepScreenOn)
                assertFalse(installed.get().settings.allowFileAccess)
                assertFalse(installed.get().settings.allowContentAccess)
                installed.get().evaluateJavascript("""
                    (() => {
                        // The widget adapter must start without replacing the protected
                        // capture or publication hooks installed at document start.
                        const guarded = (object,key) => {
                            const rule = Object.getOwnPropertyDescriptor(object,key);
                            return typeof rule?.get === 'function' && !rule.configurable;
                        };
                        if (!guarded(navigator.mediaDevices,'getUserMedia') ||
                            !guarded(RTCPeerConnection.prototype,'addTrack') ||
                            !guarded(RTCRtpSender.prototype,'replaceTrack')) return false;
                        const config = {iceServers: [{urls: ['stun:external.invalid', 'stun:conference.example.test:3478',
                            'stun:conference.example.test.external.invalid', 'turn:conference.example.test@external.invalid']}]};
                        const pc = new RTCPeerConnection(config);
                        const initial = pc.getConfiguration().iceServers.flatMap(s => s.urls);
                        pc.setConfiguration({iceServers: [{urls: 'stun:external.invalid'}]});
                        const renewed = pc.getConfiguration().iceServers;
                        const alias = globalThis.webkitRTCPeerConnection;
                        let equivalent = true;
                        if (alias) {
                            const other = new alias({iceServers: [{urls: 'stun:external.invalid'}]});
                            equivalent = other.getConfiguration().iceServers.length === 0;
                            other.close();
                        }
                        pc.close();
                        return initial.length === 1 && initial[0] === 'stun:conference.example.test:3478' &&
                            renewed.length === 0 && equivalent;
                    })()
                """.trimIndent()) {
                    iceIsPrivate.set(it == "true")
                    checkedIce.countDown()
                }
            }
            assertTrue(checkedIce.await(10, TimeUnit.SECONDS))
            assertTrue("The conference did not keep its ICE and capture protections", iceIsPrivate.get())
        } finally {
            compose.runOnUiThread {
                page.close()
                installed.get()?.let { assertFalse(it.keepScreenOn) }
            }
        }
    }
}
