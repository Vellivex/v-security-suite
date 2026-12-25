package com.vellivex.messenger

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

internal fun conferenceWebViewSupported() = supportsHardenedWebProfiles() &&
    WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
    WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)


internal const val CONFERENCE_VOICE_UNAVAILABLE =
    "Your chosen voice or camera protection is unavailable or has changed. Check voice and camera settings before joining."

internal data class ConferenceMedia(val voice: MessengerVoiceEffect, val masked: Boolean,
    val baseline: CallMediaChoice? = null) {
    fun allowed(context: Context, owner: String, video: Boolean): Boolean =
        if (baseline == null) conferenceMedia(context, owner, video) == this
        else reviewedCallMediaAllowed(context, owner, video, video, CallMediaChoice(voice, masked), baseline)
    val protectedCapture get() = masked || voice != MessengerVoiceEffect.Original
    fun notice(video: Boolean): String {
        val camera = if (!video) "" else if (masked) " · Full picture blurred" else " · Unmasked camera"
        return "Voice · " + voice.name + camera + if (protectedCapture)
            ". These settings stay on for the call. If protection fails, the call ends." else ""
    }
}

internal fun conferenceMedia(context: Context, owner: String, video: Boolean): ConferenceMedia? {
    val voice = groupVoiceEffect(context,owner,video) ?: return null
    val masked = if (video) groupMaskOnStart(context,owner) ?: return null else false
    return ConferenceMedia(voice,masked)
}

/** Read only assets from the signed APK. Keep worklet code on the same
 * origin as the widget, without enabling script blobs in its policy. */
private fun Context.conferenceScript(file: String) =
    assets.open("messenger-call/$file").bufferedReader().use { it.readText() }

private fun Context.conferenceCapture(media: ConferenceMedia): String = buildString {
    appendLine("(() => {")
    appendLine(conferenceScript("voice-chain.js"))
    appendLine(conferenceScript("camera-mask.js"))
    appendLine(conferenceScript("conference-protection.js"))
    appendLine("window.VellivexConferenceProtection('" + media.voice.name + "'," + media.masked + ");")
    appendLine("})();")
}

/** The origin and page come exclusively from the signed APK. The SFU only handles encrypted media. */
internal interface ConferenceWidgetHost {
    val url: String
    val service: ConferenceService
    val ownId: String
    fun submit(raw: String): Boolean
}

internal class MessengerConferencePage(
    private val session: ConferenceWidgetHost,
    private val video: Boolean,
    private val available: () -> Boolean,
    private val failed: () -> Unit,
    private val reviewed: ConferenceMedia = ConferenceMedia(MessengerVoiceEffect.Original,false),
) {
    private var view: WebView? = null
    private var retired = false
    private var icePolicyReady = false
    private var captureReady = !reviewed.protectedCapture
    private var captureFailed = false

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context): WebView {
        check(!retired && view == null && conferenceWebViewSupported())
        val loader = WebViewAssetLoader.Builder().addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(context)).build()
        val service = session.service
        val policy = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval' " +
            "'sha256-pQY0fuQAnnVQH5nQfjo80rzGkQzeN3JeAtAJ+1KcD4k=' 'sha256-3042zLa3JXvrJe/2n8P/XpIKwqBdNTu7fwbLZUNrzZQ='; " +
            "style-src 'self' 'unsafe-inline'; font-src 'self' data:; img-src 'self' data: blob:; " +
            "media-src 'self' blob:; worker-src 'self' blob:; frame-src 'none'; object-src 'none'; base-uri 'none'; " +
            "connect-src 'self' ${service.homeserver} ${service.sfuOrigin} ${service.sfuHttps}"
        fun unavailable() = WebResourceResponse("text/plain", "utf-8", 403, "Unavailable", emptyMap(), ByteArrayInputStream(byteArrayOf()))
        return WebView(context).also { browser ->
            view = browser
            attachHardenedWebProfile(browser, "conference:${session.ownId}")
            browser.layoutParams = ViewGroup.LayoutParams(-1, -1)
            browser.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            browser.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    val origin = "${uri.scheme}://${uri.encodedAuthority}"
                    if (origin == CONFERENCE_ORIGIN) {
                        if (request.method != "GET" || uri.encodedPath?.startsWith("/element-call/") != true ||
                            uri.pathSegments.any { it == "." || it == ".." || '/' in it || '\\' in it } ||
                            request.isForMainFrame && uri.encodedPath != "/element-call/index.html") return unavailable()
                        if (uri.encodedPath == "/element-call/vellivex-voice-processor.js") {
                            if (reviewed.voice == MessengerVoiceEffect.Original) return unavailable()
                            val module = context.conferenceScript("voice-worklet-source.js")
                                .substringAfter("String.raw`", "").substringBeforeLast("`;", "")
                            if (module.isBlank()) return unavailable()
                            return WebResourceResponse("text/javascript","utf-8",module.byteInputStream())
                        }
                        // Pin state-event membership even if a previous local widget enabled experimental sticky events.
                        if (uri.encodedPath == "/element-call/config.json") {
                            val config = """{"matrix_rtc_mode":"compatibility"}""".byteInputStream()
                            return WebResourceResponse("application/json", "utf-8", config)
                        }
                        return loader.shouldInterceptRequest(uri)?.apply {
                            when {
                                uri.encodedPath?.endsWith(".mjs") == true || uri.encodedPath?.endsWith(".js") == true -> mimeType = "text/javascript"
                                uri.encodedPath?.endsWith(".wasm") == true -> mimeType = "application/wasm"
                            }
                            responseHeaders = mapOf("Content-Security-Policy" to policy, "Referrer-Policy" to "no-referrer",
                                "X-Content-Type-Options" to "nosniff")
                        } ?: unavailable()
                    }
                    return if (!request.isForMainFrame && (origin == service.homeserver || origin == service.sfuHttps)) null else unavailable()
                }
            }
            browser.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val valid = "${request.origin.scheme}://${request.origin.encodedAuthority}" == CONFERENCE_ORIGIN &&
                        (browser.url?.startsWith("$CONFERENCE_ENTRY#?") == true) && !retired && icePolicyReady && available() &&
                        captureReady && !captureFailed && reviewed.allowed(context,session.ownId,video)
                    val resources = request.resources
                    if (valid && resources.isNotEmpty() && resources.all {
                            it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || video && it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        }) request.grant(resources) else request.deny()
                }
            }
            WebViewCompat.addWebMessageListener(browser, "VellivexCallHost", setOf(CONFERENCE_ORIGIN)) { _, message, source, mainFrame, _ ->
                if (!retired && mainFrame && source.scheme == "https" && source.authority == Uri.parse(CONFERENCE_ORIGIN).authority) {
                    when (val raw = message.data) {
                        "conference-ice-ready" -> icePolicyReady = true
                        "conference-ice-unavailable" -> failed()
                        "conference-effects-ready" -> if (!captureFailed) captureReady = true
                        "conference-effects-unavailable" -> {
                            captureFailed = true
                            captureReady = false
                            failed()
                        }
                        else -> if (!icePolicyReady || !captureReady || raw == null || !session.submit(raw)) failed()
                    }
                }
            }
            if (video && (context.applicationContext as? MessengerApplication)?.alertPreferences?.reduceCallVideo == true) {
                val limits = context.assets.open("messenger-call/conference-data.js").bufferedReader().use { it.readText() }
                WebViewCompat.addDocumentStartJavaScript(browser, limits, setOf(CONFERENCE_ORIGIN))
            }
            // Guard the final capture entry point after the optional video limits.
            if (reviewed.protectedCapture) {
                WebViewCompat.addDocumentStartJavaScript(browser, context.conferenceCapture(reviewed), setOf(CONFERENCE_ORIGIN))
            }
            WebViewCompat.addDocumentStartJavaScript(browser, conferenceIcePolicy(service), setOf(CONFERENCE_ORIGIN))
            WebViewCompat.addDocumentStartJavaScript(browser, """
                addEventListener('message', event => {
                    if (event.origin !== location.origin || event.source !== window) return;
                    const m = event.data;
                    if (m && ((m.api === 'fromWidget' && !('response' in m)) || (m.api === 'toWidget' && 'response' in m))) {
                        VellivexCallHost.postMessage(JSON.stringify(m));
                    }
                });
            """.trimIndent(), setOf(CONFERENCE_ORIGIN))
        }
    }

    fun open() {
        check(!retired)
        // Group capture is foreground-only. Avoid an automatic pause from the idle timer.
        checkNotNull(view).apply {
            keepScreenOn = true
            loadUrl(session.url)
        }
    }

    suspend fun send(message: String) = withContext(Dispatchers.Main.immediate) {
        if (!retired) {
            val data = JSONObject.quote(message)
            view?.evaluateJavascript("window.postMessage(JSON.parse($data), '$CONFERENCE_ORIGIN')", null)
        }
    }

    fun close() {
        retired = true
        view?.apply {
            keepScreenOn = false
            WebViewCompat.removeWebMessageListener(this, "VellivexCallHost")
            stopLoading()
            loadUrl("about:blank")
            onPause()
            removeAllViews()
            destroy()
        }
        view = null
    }
}


// WebRTC's STUN/TURN traffic bypasses the page's HTTP Content-Security-Policy. Signalling
// sometimes supplies public fallback servers. Strip them before Chromium starts ICE gathering.
internal fun conferenceIcePolicy(service: ConferenceService) = """
    (() => {
        try {
            const approved = new URL(${JSONObject.quote(service.sfu)}).hostname;
            const allowed = address => {
                if (typeof address !== 'string') return false;
                const parts = /^(stun|stuns|turn|turns):([^/?#@%\\\s]+)(?:\?transport=(udp|tcp))?$/i.exec(address);
                if (!parts || /[\x00-\x20\x7f]/.test(address)) return false;
                try { return new URL('https://' + parts[2]).hostname === approved; }
                catch { return false; }
            };
            const config = input => {
                const iceServers = [];
                for (const server of input?.iceServers ?? []) {
                    const listed = Array.isArray(server.urls) ? server.urls : [server.urls];
                    const urls = listed.filter(allowed);
                    if (urls.length) iceServers.push({...server, url: undefined, urls});
                }
                return {...input, iceServers};
            };
            const native = globalThis.RTCPeerConnection;
            const setConfig = native.prototype.setConfiguration;
            if (typeof setConfig !== 'function') throw Error();
            native.prototype.setConfiguration = function(input) { return setConfig.call(this, config(input)); };
            if (native.prototype.setConfiguration === setConfig) throw Error();
            const guarded = new Proxy(native, {
                construct(target, args, receiver) { return Reflect.construct(target, [config(args[0])], receiver); },
            });
            if (globalThis.webkitRTCPeerConnection) {
                if (globalThis.webkitRTCPeerConnection !== native) throw Error();
                globalThis.webkitRTCPeerConnection = guarded;
                if (globalThis.webkitRTCPeerConnection !== guarded) throw Error();
            }
            globalThis.RTCPeerConnection = guarded;
            if (globalThis.RTCPeerConnection !== guarded) throw Error();
            VellivexCallHost.postMessage('conference-ice-ready');
        } catch {
            window.stop();
            VellivexCallHost.postMessage('conference-ice-unavailable');
        }
    })();
""".trimIndent()
