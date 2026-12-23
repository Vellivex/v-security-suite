package com.vellivex.messenger

import android.Manifest
import android.content.Context
import android.webkit.WebView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/** Three native Synapse sessions and independent Android WebRTC engines use the shipping session controller. */
internal suspend fun exerciseVerifiedGroupVoiceMedia(context: Context, clients: List<MatrixRepository>,
    namespaces: List<String>, roomId: String) = coroutineScope {
    val instrument = InstrumentationRegistry.getInstrumentation()
    instrument.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
    val users = clients.map { requireNotNull(it.state.value.userId) }
    val relays = users.zip(namespaces).map { (user, namespace) -> MessengerGroupCallTransport(context, user, namespace) }
    val errors = CompletableDeferred<String>()
    val browsers = users.indices.map { index -> MessengerGroupCallWebView(false, {}, { errors.complete("media at seat $index") }) }
    val views = mutableListOf<WebView>()
    val counts = IntArray(3) { -1 }
    val sessions = mutableListOf<Job>()
    var hangingUp = false
    val activity = ActivityScenario.launch(ComponentActivity::class.java)
    try {
        activity.onActivity { host ->
            val layout = LinearLayout(host).also { it.orientation = LinearLayout.VERTICAL }
            browsers.forEach { browser ->
                val frame = browser.create(host)
                views.add(frame.getChildAt(0) as WebView)
                check(views.last().keepScreenOn)
                layout.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            host.setContentView(layout)
        }
        withTimeout(20_000) { browsers.forEach { it.ready.await() } }
        for (view in views) {
            groupJs(view, """
                (() => {
                    window.testLinks = []; window.testStreams = [];
                    const Native = RTCPeerConnection;
                    window.RTCPeerConnection = class extends Native {
                        constructor(...args) { super(...args); window.testLinks.push(this); }
                    };
                    const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                    navigator.mediaDevices.getUserMedia = async options => {
                        const stream = await get(options); window.testStreams.push(stream); return stream;
                    };
                })()
            """.trimIndent())
        }
        val previousInvitations = clients[1].state.value.messages.mapNotNull { it.groupCallEvent?.call?.id }.toSet()
        fun join(index: Int, incoming: MessengerGroupCallEvent?) {
            sessions += launch(Dispatchers.Main.immediate) {
                try {
                    runMessengerGroupCall(users[index], roomId, incoming, false, false, clients[index], relays[index],
                        browsers[index], startMuted = index == 1) {
                        counts[index] = it
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (!hangingUp) errors.complete("seat $index: ${failure.javaClass.simpleName}")
                }
            }
        }
        join(0, null)
        suspend fun invitation(index: Int): MessengerGroupCallEvent {
            fun current(state: MessengerState) = state.messages.asReversed().firstNotNullOfOrNull { it.groupCallEvent?.takeIf { e ->
                e.isInvitation && e.sender == users.first() && !e.call.video && e.call.id !in previousInvitations && e.call.current()
            } }
            val state = withTimeout(30_000) { clients[index].state.first { current(it) != null } }
            return requireNotNull(current(state))
        }
        val pendingCall = invitation(1)
        join(1, pendingCall)
        withTimeout(35_000) {
            while (withContext(Dispatchers.Main) { counts[0] < 0 || counts[1] < 0 }) {
                if (errors.isCompleted) error(errors.await())
                delay(90)
            }
        }
        check(withContext(Dispatchers.Main) { counts[0] == 0 && counts[1] == 0 })
        check(clients.none { client -> client.state.value.messages.any { message ->
            message.groupCallEvent?.let { !it.isInvitation && it.call == pendingCall.call } == true
        } }) { "An acceptance was published before the last phone registered" }
        for (view in views) check(groupJs(view, "window.testStreams.length===0 && window.testLinks.length===0") == "true") {
            "The microphone or a peer connection opened before all three people accepted"
        }
        join(2, invitation(2))
        withTimeout(70_000) {
            while (true) {
                if (errors.isCompleted) error(errors.await())
                val media = views.map { view -> groupJs(view, """
                    if (window.testLinks.length===2) Promise.all(window.testLinks.map(async pc => {
                        const rows = Array.from((await pc.getStats()).values());
                        return rows.some(r=>r.type==='inbound-rtp' && r.kind==='audio' && r.bytesReceived>0 && r.packetsReceived>0);
                    })).then(received=>{window.testReceived=received.every(Boolean)});
                    Boolean(window.testReceived && window.testStreams.length===1 &&
                        window.testStreams[0].getAudioTracks().some(t=>t.readyState==='live') &&
                        window.testStreams[0].getVideoTracks().length===0 &&
                        window.testLinks.every(pc=>pc.getConfiguration().iceServers.length===0))
                """.trimIndent()) }
                if (media.all { it == "true" }) break
                delay(120)
            }
        }
        check(withContext(Dispatchers.Main) { counts.all { it == 3 } }) {
            "Media started without three authenticated device echoes on each phone"
        }
        // Check both outgoing audio senders. The other two participants must still be unmuted.
        for ((index, view) in views.withIndex()) {
            check(groupJs(view, """
                window.testLinks.every(pc => pc.getSenders().some(sender =>
                    sender.track?.kind==='audio' && sender.track.enabled===${index != 1}))
            """.trimIndent()) == "true") { "A seat started with the wrong microphone state" }
        }
        withContext(Dispatchers.Main) {
            browsers[1].command("mute", org.json.JSONObject().put("value", false))
            browsers[1].command("focus", org.json.JSONObject().put("value", 1))
        }
        val expected = users.filter { it != users[1] }.sorted().last()
        withTimeout(5_000) {
            while (groupJs(views[1], """
                window.testLinks.every(pc => pc.getSenders().some(sender =>
                    sender.track?.kind==='audio' && sender.track.enabled)) &&
                    document.querySelectorAll('figure.focus').length===1 &&
                    document.querySelector('figure.focus figcaption').textContent===${org.json.JSONObject.quote(expected)}
            """.trimIndent()) != "true") delay(80)
        }
        withContext(Dispatchers.Main) {
            browsers[1].command("focus", org.json.JSONObject().put("value", -1))
        }
        withTimeout(5_000) {
            while (groupJs(views[1], "document.querySelectorAll('figure.focus').length===0") != "true") delay(80)
        }
        withContext(Dispatchers.Main) { hangingUp = true }
        sessions.first().cancelAndJoin()
        // The two remaining clients independently discover the closed authenticated seat through their next lease.
        withTimeout(16_000) { sessions.drop(1).forEach { it.join() } }
    } finally {
        withContext(Dispatchers.Main) {
            hangingUp = true
            browsers.forEach { it.close() }
            check(views.none { it.keepScreenOn })
        }
        sessions.forEach { it.cancelAndJoin() }
        activity.close()
    }
}

private suspend fun groupJs(view: WebView, source: String): String = withContext(Dispatchers.Main) {
    withTimeout(5_000) {
        suspendCancellableCoroutine { result -> view.evaluateJavascript(source) { raw ->
            if (result.isActive) result.resume(raw ?: "null")
        } }
    }
}
