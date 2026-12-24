package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.ByteArrayInputStream

private const val CALL_ORIGIN = "https://appassets.androidplatform.net"
private const val CALL_DOCUMENT = "$CALL_ORIGIN/call.html"

// Only a .local UDP host candidate needs multicast DNS. Do not resolve or
// retain names, IP addresses or candidate lists outside WebRTC.
internal fun needsCallMulticast(sdp: String, relayOnly: Boolean): Boolean {
    if (relayOnly || sdp.length !in 1..65_000) return false
    return sdp.lineSequence().any { line ->
        if (!line.startsWith("a=candidate:") || line.length > 2048) return@any false
        val parts = line.split(' ', limit = 9)
        if (parts.size < 8 || !parts[2].equals("udp", ignoreCase = true)) return@any false
        // WebRTC may include a final DNS root dot. Leave the SDP untouched.
        val host = parts[4].removeSuffix(".")
        host.length in 7..69 && host.endsWith(".local", ignoreCase = true) &&
            host.dropLast(6).all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } &&
            (parts[5].toIntOrNull() ?: 0) in 1..65535 && parts[6] == "typ" && parts[7] == "host"
    }
}

// A caller can use the single restart during initial setup or a later handoff.
// Only the latter may reacquire setup resources, for the remaining time.
internal class CallRecoveryLease {
    private var established = false
    private var interruptedAt: Long? = null
    private var used = false

    fun status(value: String, now: Long) {
        if (value == "connected") {
            established = true
            interruptedAt = null
        } else if (value == "reconnecting" && established && interruptedAt == null) {
            interruptedAt = now
        }
    }

    fun claim(signal: JSONObject, now: Long): Long? {
        if (used || signal.opt("type") != "offer" || signal.opt("restart") != true) return null
        used = true
        if (!established) return null
        val left = CALL_RECONNECT_MS - (now - (interruptedAt ?: now))
        return left.takeIf { it in 1..CALL_RECONNECT_MS }
    }
}

/** Main-thread only. No lock while ringing. Setup and recovery have distinct, bounded lifetimes. */
private class CallSetupResources(private val context: Context, private val handler: Handler) {
    private var cpu: PowerManager.WakeLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val timeout = Runnable { release() }
    private var accepted = false
    private var finished = false
    private val recovery = CallRecoveryLease()

    fun status(value: String) {
        recovery.status(value, SystemClock.elapsedRealtime())
        if (value == "connected") release()
    }

    private fun start(duration: Long) {
        finished = false
        if (!handler.postDelayed(timeout, duration)) return release()
        // Keep setup going through sleep, without lighting the screen,
        // resuming a camera, or changing any call expiry deadline.
        cpu = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Vellivex:CallSetup")
                ?.apply { setReferenceCounted(false); acquire(duration) }
        }.getOrNull()
    }

    fun signal(data: String, relayOnly: Boolean) {
        if (data.length !in 1..68_000) return
        val signal = runCatching { JSONObject(data) }.getOrNull() ?: return
        val duration = recovery.claim(signal, SystemClock.elapsedRealtime())
        if (finished && accepted && duration != null) start(duration)
        if (finished) return
        when (signal.optString("type")) {
            "accept" -> {
                if (accepted) return
                accepted = true
                start(CALL_SETUP_MS)
            }
            "offer", "answer" -> {
                if (!accepted || multicast != null || !needsCallMulticast(signal.optString("sdp"), relayOnly)) return
                multicast = runCatching {
                    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
                    val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return
                    context.applicationContext.getSystemService(WifiManager::class.java)
                        ?.createMulticastLock("Vellivex:CallSetup")
                        ?.apply { setReferenceCounted(false); acquire() }
                }.getOrNull()
            }
        }
    }

    fun release() {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeout)
        runCatching { multicast?.let { if (it.isHeld) it.release() } }
        runCatching { cpu?.let { if (it.isHeld) it.release() } }
        multicast = null
        cpu = null
    }
}

internal fun callScreenUnlocked(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

/** Only shipped resources are reachable. The local renderer receives independent
 * media keys. Session tokens and the SDP signalling key remain native. */
internal class MessengerCallWebView(private val video: Boolean, val onStatus: (String) -> Unit,
    val onFailure: (String) -> Unit, private val audioOnly: Boolean = false,
    private val onRouteHint: (DirectCallStage) -> Unit = {},
    private val onRelayAudio: (Boolean) -> Unit = {},
    private val onPlaybackPaused: (Boolean) -> Unit = {},
    private val onVoiceChanged: (MessengerVoiceEffect) -> Unit = {},
    private val onCameraUnavailable: () -> Unit = {}) {
    val events = MessengerLiveCallEvents()
    val ready = CompletableDeferred<Unit>()
    val overlay = VideoOverlay(ready) { script -> run(script) }
    val outgoing = Channel<String>(4)
    private val handler = Handler(Looper.getMainLooper())
    private var view: WebView? = null
    private var setup: CallSetupResources? = null
    private var onlyRelay = true
    @Volatile private var started = false
    @Volatile private var cameraAllowed = video && !audioOnly
    private var rendererGone = false
    @Volatile private var closed = false
    private val movingMasks = CallMaskTracking()

    @Keep
    private inner class Bridge(private val app: Context) {
        // Read synchronously around capture. A queued camera-off command can otherwise
        // trail completion of the initial permission request on the renderer thread.
        @JavascriptInterface fun canCaptureCamera(): Boolean =
            !closed && started && cameraAllowed && callScreenUnlocked(app)
        @JavascriptInterface fun trackMask(width: Int, height: Int, setup: String, luma: String): String =
            if (setup == "clear" || canCaptureCamera()) movingMasks.process(width,height,setup,luma) else ""
        @JavascriptInterface fun toggleVideoControls() {
            handler.post { if (video && !closed && started) overlay.tap() }
        }
        @JavascriptInterface fun callActivity(seat: Int, value: String) {
            if (seat == 0 && value.length <= 6) handler.post { if (!closed && started) events.receive(seat, value) }
        }
        @JavascriptInterface fun ready() { handler.post { if (!closed) ready.complete(Unit) } }
        @JavascriptInterface fun send(data: String) {
            if (data.length in 1..68_000) handler.post {
                if (!closed && started) {
                    setup?.signal(data, onlyRelay)
                    if (!outgoing.trySend(data).isSuccess) fail("media")
                }
            }
        }
        @JavascriptInterface fun status(value: String) { handler.post {
            if (!closed && started && value in setOf("connected", "connecting", "reconnecting")) {
                setup?.status(value)
                onStatus(value)
            }
        } }
        @JavascriptInterface fun relayAudio(tcp: Boolean) { handler.post {
            if (!closed && started && onlyRelay) onRelayAudio(tcp)
        } }
        @JavascriptInterface fun playbackPaused(paused: Boolean) { handler.post {
            if (!closed && started) onPlaybackPaused(paused)
        } }
        @JavascriptInterface fun routeHint(value: String) {
            if (value.length <= 7) handler.post {
                if (!closed && started) callRouteStage(value, onlyRelay)?.let(onRouteHint)
            }
        }
        @JavascriptInterface fun cameraUnavailable() { handler.post {
            if (!closed && cameraAllowed) {
                cameraAllowed = false
                onCameraUnavailable()
            }
        } }
        @JavascriptInterface fun voiceChanged(value: String) { handler.post {
            if (!closed) MessengerVoiceEffect.entries.firstOrNull { it.name == value }?.let(onVoiceChanged)
        } }
        @JavascriptInterface fun failure(reason: String) { handler.post {
            if (!closed) fail(when (reason) {
                "network", "negotiation", "route", "protection", "voice" -> reason
                else -> "media"
            })
        } }
    }

    @MainThread private fun fail(reason: String) {
        setup?.release()
        onFailure(reason)
    }

    @MainThread
    fun prepare(context: Context) {
        check(Looper.myLooper() === handler.looper && !closed)
        if (view == null) createWebView(context.applicationContext)
    }

    @MainThread
    fun create(context: Context): FrameLayout = attach(context)

    @MainThread
    fun attach(context: Context): FrameLayout = FrameLayout(context).also { frame ->
        check(Looper.myLooper() === handler.looper)
        if (!closed) {
            try {
                val web = view ?: createWebView(context.applicationContext)
                (web.parent as? ViewGroup)?.removeView(web)
                frame.addView(web)
            } catch (_: RuntimeException) { handler.post { if (!closed) fail("media") } }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView = WebView(context).apply {
        view = this
        // The WebView is not attached yet, so its own handler can still be null.
        // Use the session queue that also owns setup, callbacks and teardown.
        setup = CallSetupResources(context.applicationContext, this@MessengerCallWebView.handler)
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.domStorageEnabled = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.mediaPlaybackRequiresUserGesture = false
        setDownloadListener { _, _, _, _, _ -> }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.method == "GET") callFrameAsset(context.assets, request.url.toString())?.let { return it }
                val resource = if (request.method != "GET") null else when (request.url.toString()) {
                    CALL_DOCUMENT -> "text/html" to "index.html"
                    "$CALL_ORIGIN/controls.js" -> "application/javascript" to "controls.js"
                    "$CALL_ORIGIN/client.js" -> "application/javascript" to "client.js"
                    else -> null
                }
                if (resource == null) return WebResourceResponse("text/plain", "utf-8", 404, "Not found",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
                return WebResourceResponse(resource.first, "utf-8", 200, "OK", mapOf(
                    "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff",
                    "Permissions-Policy" to "camera=(self), microphone=(self), geolocation=()",
                ), context.assets.open("messenger-call/${resource.second}"))
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererGone = true
                if (!closed) fail("media")
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val origin = request.origin
                val trusted = origin.scheme == "https" && origin.host == Uri.parse(CALL_ORIGIN).host &&
                    origin.port in listOf(-1, 443) && origin.userInfo == null && url == CALL_DOCUMENT
                val allowed = buildSet {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (cameraAllowed && isShown && callScreenUnlocked(context) &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                        add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                }
                if (!closed && started && trusted && request.resources.isNotEmpty() && request.resources.all { it in allowed })
                    request.grant(request.resources)
                else request.deny()
            }
        }
        addJavascriptInterface(Bridge(context.applicationContext), "MessengerCall")
        loadUrl(CALL_DOCUMENT)
    }

    @Synchronized fun start(caller: Boolean, allowStun: Boolean, invite: MessengerCallInvite, mediaRelay: JSONObject? = null,
        relayOnly: Boolean = false, preferTcp: Boolean = false, reduceVideo: Boolean = false,
        voice: MessengerVoiceEffect = MessengerVoiceEffect.Original, maskAtStart: Boolean = false) {
        check(!closed && !started)
        require(!relayOnly || mediaRelay != null)
        require(invite.video == video)
        val media = invite.mediaKeys(caller)
        onlyRelay = relayOnly
        started = true
        val relay = if (allowStun || relayOnly) mediaRelay?.toString() ?: "null" else "null"
        run("window.callStart($caller,$video,$allowStun,$relay,$relayOnly,$cameraAllowed,$audioOnly,${relayOnly && preferTcp},$reduceVideo,$media,${JSONObject.quote(voice.name)},$maskAtStart)")
    }
    fun receive(json: String) = run("window.callReceive(JSON.parse(${JSONObject.quote(json)}))", json)
    fun networkChanged() {
        if (started && !closed) run("window.callNetworkChanged?.()")
    }
    fun checkAudio() {
        if (started && !closed) run("window.callCheckAudio?.()")
    }
    // Explicit local playback gesture only. Do not acquire capture or change routing.
    @MainThread fun resumeAudio() {
        val web = view ?: return
        if (closed || !started || !web.isShown || !callScreenUnlocked(web.context)) return
        try { web.evaluateJavascript("window.callResumeAudio?.()", null) }
        catch (_: RuntimeException) { fail("media") }
    }
    fun changeVoice(effect: MessengerVoiceEffect) = run("window.callVoice(${JSONObject.quote(effect.name)})")
    fun mute(value: Boolean) = run("window.callMute($value)")
    fun mask(value: Boolean) {
        if (cameraAllowed && video && !audioOnly) run("window.callMask($value)")
    }
    fun switchCamera() {
        if (cameraAllowed && video) run("window.callSwitchCamera()")
    }
    fun gesture(value: String) = run("window.VellivexCallControls.share(${JSONObject.quote(value)})")
    fun camera(value: Boolean) {
        cameraAllowed = video && !audioOnly && value
        if (started) run("window.callCamera($cameraAllowed)")
    }
    private fun run(js: String, signal: String? = null) {
        // Network and permission continuations can resume off the View thread. Post every
        // command to the same queue to preserve start/offer/answer order across callers.
        handler.post {
            if (!closed) {
                if (started && signal != null) setup?.signal(signal, onlyRelay)
                try { view?.evaluateJavascript(js, null) }
                catch (_: RuntimeException) { fail("media") }
            }
        }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        cameraAllowed = false
        movingMasks.close()
        ready.cancel()
        outgoing.close()
        if (Looper.myLooper() === handler.looper) destroyView() else handler.post { destroyView() }
    }

    @MainThread private fun destroyView() {
        setup?.release()
        setup = null
        view?.apply {
            if (!rendererGone) {
                removeJavascriptInterface("MessengerCall")
                evaluateJavascript("if (window.callStop) window.callStop()", null)
                onPause()
                stopLoading()
            }
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        view = null
    }
}
