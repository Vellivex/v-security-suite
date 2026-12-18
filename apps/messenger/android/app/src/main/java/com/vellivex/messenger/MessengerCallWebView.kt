package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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

internal fun callScreenUnlocked(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

/** Only the shipped resources are reachable. Neither session tokens nor invitation keys enter JavaScript. */
internal class MessengerCallWebView(private val video: Boolean, val onStatus: (String) -> Unit,
    val onFailure: (String) -> Unit, private val onCameraUnavailable: () -> Unit = {}) {
    val events = MessengerLiveCallEvents()
    val ready = CompletableDeferred<Unit>()
    val outgoing = Channel<String>(4)
    private val handler = Handler(Looper.getMainLooper())
    private var view: WebView? = null
    @Volatile private var started = false
    @Volatile private var cameraAllowed = video
    private var rendererGone = false
    @Volatile private var closed = false

    @Keep
    private inner class Bridge(private val app: Context) {
        // Read synchronously around capture. A queued camera-off command can otherwise
        // trail completion of the initial permission request on the renderer thread.
        @JavascriptInterface fun canCaptureCamera(): Boolean =
            !closed && started && cameraAllowed && callScreenUnlocked(app)
        @JavascriptInterface fun callActivity(seat: Int, value: String) {
            if (seat == 0 && value.length <= 6) handler.post { if (!closed && started) events.receive(seat, value) }
        }
        @JavascriptInterface fun ready() { handler.post { if (!closed) ready.complete(Unit) } }
        @JavascriptInterface fun send(data: String) {
            if (data.length in 1..68_000) handler.post {
                if (!closed && started && !outgoing.trySend(data).isSuccess) onFailure("media")
            }
        }
        @JavascriptInterface fun status(value: String) { handler.post {
            if (!closed && value in setOf("connected", "connecting", "reconnecting")) onStatus(value)
        } }
        @JavascriptInterface fun cameraUnavailable() { handler.post {
            if (!closed && cameraAllowed) {
                cameraAllowed = false
                onCameraUnavailable()
            }
        } }
        @JavascriptInterface fun failure(reason: String) { handler.post {
            if (!closed) onFailure(if (reason == "route") "route" else "media")
        } }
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
            } catch (_: RuntimeException) { handler.post { if (!closed) onFailure("media") } }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView = WebView(context).apply {
        view = this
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
                if (!closed) onFailure("media")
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

    @Synchronized fun start(caller: Boolean, allowStun: Boolean, mediaRelay: JSONObject? = null, relayOnly: Boolean = false) {
        check(!closed && !started)
        require(!relayOnly || mediaRelay != null)
        started = true
        val relay = if (allowStun || relayOnly) mediaRelay?.toString() ?: "null" else "null"
        run("window.callStart($caller,$video,$allowStun,$relay,$relayOnly,$cameraAllowed)")
    }
    fun receive(json: String) = run("window.callReceive(JSON.parse(${JSONObject.quote(json)}))")
    fun mute(value: Boolean) = run("window.callMute($value)")
    fun switchCamera() {
        if (cameraAllowed && video) run("window.callSwitchCamera()")
    }
    fun gesture(value: String) = run("window.VellivexCallControls.share(${JSONObject.quote(value)})")
    fun camera(value: Boolean) {
        cameraAllowed = video && value
        if (started) run("window.callCamera($cameraAllowed)")
    }
    private fun run(js: String) {
        // Network and permission continuations can resume off the View thread. Post every
        // command to the same queue to preserve start/offer/answer order across callers.
        handler.post {
            if (!closed) {
                try { view?.evaluateJavascript(js, null) }
                catch (_: RuntimeException) { onFailure("media") }
            }
        }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        cameraAllowed = false
        ready.cancel()
        outgoing.close()
        if (Looper.myLooper() === handler.looper) destroyView() else handler.post { destroyView() }
    }

    @MainThread private fun destroyView() {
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
