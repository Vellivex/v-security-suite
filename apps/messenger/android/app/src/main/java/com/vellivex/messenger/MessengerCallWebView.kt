package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.ByteArrayInputStream

private const val CALL_ORIGIN = "https://appassets.androidplatform.net"

/** Only the two shipped resources are reachable. Neither session tokens nor invitation keys enter JavaScript. */
internal class MessengerCallWebView(private val video: Boolean, val onStatus: (String) -> Unit,
    val onFailure: (String) -> Unit) {
    val ready = CompletableDeferred<Unit>()
    val outgoing = Channel<String>(4)
    private val handler = Handler(Looper.getMainLooper())
    private val page = MessengerCallPage(video, "messenger-call", "call.html", setOf("client.js"),
        "MessengerCall", { started }, { onFailure("media") })
    private var started = false
    @Volatile private var closed = false

    @Keep
    private inner class Bridge {
        @JavascriptInterface fun ready() { handler.post { if (!closed) ready.complete(Unit) } }
        @JavascriptInterface fun send(data: String) {
            if (data.length in 1..68_000) handler.post {
                if (!closed && started && !outgoing.trySend(data).isSuccess) onFailure("media")
            }
        }
        @JavascriptInterface fun status(value: String) { handler.post {
            if (!closed && value in setOf("connected", "connecting", "reconnecting")) onStatus(value)
        } }
        @JavascriptInterface fun failure(reason: String) { handler.post {
            if (!closed) onFailure(if (reason == "route") "route" else "media")
        } }
    }

    fun create(context:Context):FrameLayout = page.create(context,Bridge())

    fun start(caller: Boolean, allowStun: Boolean) {
        check(!closed && !started)
        started = true
        page.run("window.callStart($caller,$video,$allowStun)")
    }
    fun receive(json: String) = page.run("window.callReceive(JSON.parse(${JSONObject.quote(json)}))")
    fun mute(value: Boolean) = page.run("window.callMute($value)")
    fun camera(value: Boolean) = page.run("window.callCamera($value)")
    fun close() {
        if (closed) return
        closed = true
        ready.cancel()
        outgoing.close()
        page.close("if (window.callStop) window.callStop()")
    }
}

/** Only the explicitly packaged, local HTML and JavaScript can run with the native media bridge. */
internal class MessengerCallPage(private val video:Boolean, private val assetDirectory:String, documentName:String,
    private val assetScripts:Set<String>, private val bridgeName:String, private val mayCapture:()->Boolean,
    private val onFailure:()->Unit) {
    private val document="$CALL_ORIGIN/$documentName"
    private val handler=Handler(Looper.getMainLooper())
    private var view:WebView?=null
    private var rendererGone=false
    private var closed=false
    fun create(context: Context, bridge: Any): FrameLayout = FrameLayout(context).also { frame ->
        try { frame.addView(createWebView(context,bridge)) }
        catch (_: RuntimeException) { handler.post { if (!closed) onFailure() } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, bridge: Any): WebView = WebView(context).apply {
        view = this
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
                val full = request.url.toString()
                val file = when {
                    request.method != "GET" -> null
                    full == document -> "index.html"
                    else -> assetScripts.firstOrNull { full == "$CALL_ORIGIN/$it" }
                }
                val resource = file?.let { (if (it=="index.html") "text/html" else "application/javascript") to it }
                if (resource == null) return WebResourceResponse("text/plain", "utf-8", 404, "Not found",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
                return WebResourceResponse(resource.first, "utf-8", 200, "OK", mapOf(
                    "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff",
                    "Permissions-Policy" to "camera=(self), microphone=(self), geolocation=()",
                ), context.assets.open("$assetDirectory/${resource.second}"))
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererGone = true
                if (!closed) onFailure()
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val origin = request.origin
                val trusted = origin.scheme == "https" && origin.host == Uri.parse(CALL_ORIGIN).host &&
                    origin.port in listOf(-1, 443) && origin.userInfo == null && url == document
                val allowed = buildSet {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (video && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                        add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                }
                if (!closed && mayCapture() && trusted && request.resources.isNotEmpty() && request.resources.all { it in allowed })
                    request.grant(request.resources)
                else request.deny()
            }
        }
        addJavascriptInterface(bridge,bridgeName)
        loadUrl(document)
    }

    fun run(js:String) { if(!closed) view?.evaluateJavascript(js,null) }
    fun close(stop:String) {
        if(closed) return
        closed=true
        view?.apply {
            if (!rendererGone) {
                removeJavascriptInterface(bridgeName)
                evaluateJavascript(stop, null)
                onPause()
                stopLoading()
            }
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        view = null
    }
}
