package com.vellivex.messenger

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.LinearLayout
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Observes actual media and admitted key delivery inside the packaged widget. No payload or token leaves the WebView. */
internal class MessengerConferenceWidgetProbe(
    private val session: MessengerConferenceSession,
    private val scope: CoroutineScope,
    private val role: String?,
) {
    private val finished = CompletableDeferred<Unit>()
    private val page = MessengerConferencePage(session, true, { !finished.isCompleted }, {
        finished.completeExceptionally(AssertionError("Packaged conference WebView rejected a frame"))
    })
    private lateinit var web: WebView
    private lateinit var driver: Job

    suspend fun attach(parent: LinearLayout) = withContext(Dispatchers.Main.immediate) {
        web = page.create(parent.context)
        parent.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        WebViewCompat.addDocumentStartJavaScript(web, observeMedia(role), setOf(CONFERENCE_ORIGIN))
        driver = scope.launch {
            try {
                session.run(page::send) { finished.complete(Unit) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                finished.completeExceptionally(AssertionError("Packaged conference driver stopped"))
            }
        }
        page.open()
    }

    private suspend fun javascript(script: String): String = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            web.evaluateJavascript(script) { value -> if (continuation.isActive) continuation.resume(value ?: "null") }
        }
    }

    suspend fun join() = withTimeout(90_000L) {
        // A real Android touch, including WebView user activation for the camera, audio and WebRTC.
        val button = """(() => {
            const b = document.querySelector('[data-testid="lobby_joinCall"]');
            if (!b || b.disabled) return null;
            b.scrollIntoView({block:"center"});
            const r = b.getBoundingClientRect(), x = r.x + r.width/2, y = r.y + r.height/2;
            return b.contains(document.elementFromPoint(x, y)) ? [x,y,innerWidth] : null;
        })()"""
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        while (javascript("window.vxConferenceMedia?.progress().join_clicked === true") != "true") {
            check(!finished.isCompleted) { "Conference ended before the join gesture" }
            val raw = javascript(button)
            if (raw.startsWith("[")) {
                val coords = JSONArray(raw)
                val point = withContext(Dispatchers.Main.immediate) {
                    web.requestFocus()
                    suspendCancellableCoroutine<Unit> { continuation ->
                        web.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                if (continuation.isActive) continuation.resume(Unit)
                            }
                        })
                    }
                    val location = IntArray(2).also { web.getLocationOnScreen(it) }
                    val scale = web.width / coords.getDouble(2)
                    Pair((location[0] + scale * coords.getDouble(0)).toFloat(),
                        (location[1] + scale * coords.getDouble(1)).toFloat())
                }
                withContext(Dispatchers.IO) {
                    val start = SystemClock.uptimeMillis()
                    fun touch(action: Int) {
                        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, point.first, point.second, 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                    }
                    touch(MotionEvent.ACTION_DOWN)
                    delay(45)
                    touch(MotionEvent.ACTION_UP)
                }
            }
            delay(300)
        }
    }

    suspend fun awaitMedia() = withTimeout(120_000L) {
        while (javascript("window.vxConferenceMedia?.received() === true") != "true") {
            check(!finished.isCompleted) { "Conference ended before verified media arrived" }
            delay(250)
        }
    }

    suspend fun mediaProgress(): JSONObject = withTimeoutOrNull(2_000) {
        if (!::web.isInitialized) return@withTimeoutOrNull null
        val raw = javascript("window.vxConferenceMedia?.progress() || ({})")
        if (raw.startsWith("{")) JSONObject(raw) else null
    } ?: JSONObject()

    suspend fun hangUp() = withTimeout(20_000L) {
        session.requestLeave()
        finished.await()
        while (javascript("window.vxConferenceMedia?.released() === true") != "true") delay(200)
    }

    suspend fun close() {
        if (::driver.isInitialized) driver.cancelAndJoin()
        withContext(Dispatchers.Main.immediate) {
            if (::web.isInitialized) (web.parent as? LinearLayout)?.removeView(web)
            page.close()
        }
    }

    companion object {
        private fun observeMedia(role: String?) = """
            (() => {
                const pcs = new Set(), captured = new Set(), transforms = new WeakSet();
                let admitted = false, receivedKey = false, media = false, sampling = false, streak = 0;
                const progress = {observed: true};
                const meters = new Map();
                let context;
                // These analyser branches have no connection to an output or to the call senders.
                // The two frequencies identify the generated microphone clip and exclude the default beep.
                const sourceTag = ${if (role == "B") "[697,1209]" else "[941,1477]"};
                const peerTag = ${if (role == "A") "[697,1209]" else "[941,1477]"};
                function hasMarker(track, tag) {
                    if (!track || track.readyState !== 'live' || context?.state !== 'running') return false;
                    let meter = meters.get(track);
                    if (!meter) {
                        const source = context.createMediaStreamSource(new MediaStream([track]));
                        const analyser = context.createAnalyser();
                        analyser.fftSize = 2048;
                        analyser.smoothingTimeConstant = 0;
                        source.connect(analyser);
                        meter = {source, analyser, bins: new Float32Array(analyser.frequencyBinCount)};
                        meters.set(track, meter);
                        track.addEventListener('ended', () => { source.disconnect(); meters.delete(track); }, {once:true});
                    }
                    meter.analyser.getFloatFrequencyData(meter.bins);
                    // Natural speech can have peaks at these frequencies. Require the pair to dominate the speech band.
                    const binAt = hz => Math.round(hz * meter.analyser.fftSize / context.sampleRate);
                    const [first, second] = tag.map(binAt);
                    let firstPower = 0, secondPower = 0, totalPower = 0;
                    for (let i = binAt(250); i <= binAt(4000); i++) {
                        const power = 10 ** (meter.bins[i] / 10);
                        totalPower += power;
                        if (Math.abs(i - first) <= 2) firstPower += power;
                        if (Math.abs(i - second) <= 2) secondPower += power;
                    }
                    return totalPower > 1e-6 && firstPower > 0.20 * totalPower &&
                        secondPower > 0.20 * totalPower && firstPower + secondPower > 0.88 * totalPower;
                }
                addEventListener('click', event => {
                    if (event.isTrusted && event.composedPath().some(node => node.matches?.('[data-testid="lobby_joinCall"]'))) {
                        progress.join_clicked = true;
                        context ??= new AudioContext();
                        void context.resume().catch(() => {});
                    }
                }, true);
                for (const cls of [RTCRtpReceiver, RTCRtpSender]) {
                    const original = cls.prototype.createEncodedStreams;
                    if (original) cls.prototype.createEncodedStreams = function(...args) {
                        const result = original.apply(this, args);
                        transforms.add(this);
                        return result;
                    };
                }
                const Peer = RTCPeerConnection;
                window.RTCPeerConnection = class extends Peer {
                    constructor(...args) { super(...args); pcs.add(this); }
                };
                const devices = navigator.mediaDevices;
                const capture = devices.getUserMedia.bind(devices);
                devices.getUserMedia = async constraints => {
                    const stream = await capture(constraints);
                    for (const track of stream.getTracks()) captured.add(track);
                    return stream;
                };
                addEventListener('message', e => {
                    if (e.source !== window || e.origin !== location.origin) return;
                    const m = e.data;
                    if (m?.api === 'fromWidget' && m.action === 'org.matrix.msc4533.rtc_livekit_get_token') {
                        progress.token_requested = true;
                        if (m.response?.error) progress.token_denied = true;
                        if (m.response && !m.response.error) admitted = true;
                    }
                    if (m?.api === 'fromWidget' && m.action === 'send_to_device' && !m.response) progress.key_requested = true;
                    if (m?.api === 'toWidget' && m.action === 'send_to_device' && !m.response
                        && m.data?.type === 'io.element.call.encryption_keys' && m.data.encrypted === true
                        && m.requestId?.startsWith('vx-proof-')) receivedKey = true;
                });
                const encrypted = d => transforms.has(d) || d.transform != null;
                const protectedKind = (arr, kind) => arr.some(d => d.track?.kind === kind && encrypted(d));
                let previousFrames = 0, previousAudio = 0, previousInput = 0, previousBytes = 0;
                setInterval(async () => {
                    if (sampling || media) return;
                    sampling = true;
                    try {
                        const active = [...pcs].filter(pc => pc.connectionState === 'connected');
                        const senders = active.flatMap(pc => pc.getSenders()), receivers = active.flatMap(pc => pc.getReceivers());
                        for (const sender of senders.filter(d => d.track?.kind === 'audio')) {
                            if (sender.track.enabled && !sender.track.muted) progress.audio_sender_enabled = true;
                            if (hasMarker(sender.track, sourceTag)) progress.source_marker = true;
                        }
                        for (const receiver of receivers.filter(d => d.track?.kind === 'audio')) {
                            if (receiver.track.enabled && !receiver.track.muted) progress.audio_receiver_enabled = true;
                            if (hasMarker(receiver.track, peerTag)) progress.remote_marker = true;
                        }
                        let audio = 0, frames = 0, input = 0, bytes = 0;
                        for (const pc of active) {
                            const stats = await pc.getStats();
                            for (const s of stats.values()) {
                                if (s.kind === 'audio') {
                                    if (s.type === 'media-source') input += s.totalAudioEnergy || 0;
                                    if (s.type === 'outbound-rtp' && s.packetsSent > 0) progress.sent_audio_packets = true;
                                    if (s.type === 'inbound-rtp' && s.packetsReceived > 0) {
                                        progress.received_audio_packets = true;
                                        if (Number.isFinite(s.totalAudioEnergy)) progress.audio_meter_available = true;
                                        if (Number.isFinite(s.totalSamplesReceived)) progress.audio_samples_available = true;
                                        if (s.jitterBufferEmittedCount > 0) progress.audio_jitter_emitted = true;
                                        if (s.totalSamplesReceived > (s.concealedSamples || 0)) progress.received_audio_samples = true;
                                        if (s.concealedSamples > 0) progress.received_audio_concealment = true;
                                        bytes += s.bytesReceived || 0;
                                        audio += s.totalAudioEnergy || 0;
                                    }
                                } else if (s.kind === 'video' && s.type === 'inbound-rtp' && s.packetsReceived > 0) {
                                    frames += s.framesDecoded || 0;
                                }
                            }
                        }
                        const playing = [...document.querySelectorAll('video')].some(v => v.videoWidth > 0 &&
                            v.readyState >= 2 && v.srcObject?.getVideoTracks().some(t => receivers.some(r => r.track?.id === t.id)));
                        for (const el of document.querySelectorAll('audio')) {
                            if (el.srcObject?.getAudioTracks().some(t => receivers.some(r => r.track?.id === t.id))) {
                                progress.attached_audio = true;
                                if (!el.paused && !el.muted && el.volume > 0 && el.readyState >= 2) progress.playing_audio = true;
                            }
                        }
                        const protectedMedia = ['audio','video'].every(kind =>
                            protectedKind(senders, kind) && protectedKind(receivers, kind));
                        if (active.length) progress.connected = true;
                        if (input > previousInput) progress.input_audio_energy = true;
                        if (previousBytes > 0 && bytes > previousBytes) progress.audio_bytes_growing = true;
                        previousBytes = bytes;
                        previousInput = input;
                        if (audio > previousAudio) progress.decoded_audio = true;
                        if (frames > previousFrames) progress.decoded_video = true;
                        if (playing) progress.playing_video = true;
                        if (protectedMedia) progress.protected_tracks = true;
                        streak = admitted && receivedKey && playing && protectedMedia && progress.playing_audio &&
                            progress.source_marker && progress.received_audio_samples &&
                            (${role == null} || progress.remote_marker) &&
                            audio > previousAudio && frames > previousFrames ? streak + 1 : 0;
                        previousFrames = frames; previousAudio = audio;
                        media = streak >= 2;
                    } finally { sampling = false; }
                }, 750);
                window.vxConferenceMedia = {
                    received: () => media,
                    progress: () => ({...progress, admitted, received_key: receivedKey, peer_created: pcs.size > 0,
                        capture_audio: [...captured].some(t => t.kind === 'audio'),
                        capture_video: [...captured].some(t => t.kind === 'video')}),
                    released: () => captured.size > 0 && [...captured].every(t => t.readyState === 'ended') &&
                        [...pcs].every(pc => pc.connectionState === 'closed'),
                };
            })();
        """.trimIndent()
    }
}
