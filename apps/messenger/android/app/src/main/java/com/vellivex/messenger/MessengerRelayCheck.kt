package com.vellivex.messenger

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val ORIGIN = "https://appassets.androidplatform.net"
private const val DOCUMENT = "$ORIGIN/probe.html"

internal enum class RelayCheck(val heading: String, val detail: String, val busy: Boolean = false) {
    Ready("Test relay audio", "Send two short, generated audio streams through the relay on this phone. " +
        "It sees your IP address and uses some of the shared data allowance. No microphone, camera or contact is used. Nothing plays out loud."),
    Loading("Checking settings", "Getting temporary relay access…", true),
    Opening("Contacting the relay", "Requesting two connections…", true),
    Connecting("Testing the route", "Connecting the two ends through the relay…", true),
    Receiving("Checking audio", "Waiting for audio packets in both directions…", true),
    Passed("Audio travelled both ways", "The relay carried test audio on this phone. Run this check on the other phone too. " +
        "A call is still needed to check microphones, speakers and the link between the phones. " +
        "If only TCP worked, one-to-one relay calls can try it first on this network for ten minutes."),
    NoSettings("Relay settings unavailable", "Check your sign-in and internet connection, then try again. The trial may have ended."),
    NoRelay("Couldn’t reach the relay", "Relay settings were available, but the phone couldn’t open both connections. Try a different network."),
    NoRoute("Relay route failed", "The relay assigned both connections, but they couldn’t connect to each other."),
    NoAudio("Connected without audio", "A relay route opened, but audio packets did not arrive both ways."),
    Stopped("Check stopped", "Return to Calls and try again while this phone is unlocked and no call is active."),
    Unavailable("Check unavailable", "The audio test could not finish on this phone. Check Android System WebView and try again.")
}

// A usable UDP allocation may still fail to deliver media. As in a real
// relay-only call, try the paired TCP route within the same time limit.
internal fun RelayCheck.tryPairedRoute(): Boolean = when (this) {
    RelayCheck.NoRelay, RelayCheck.NoRoute, RelayCheck.NoAudio -> true
    else -> false
}

internal fun relayCheckStep(value: String): RelayCheck = when (value) {
    "ready", "starting" -> RelayCheck.Loading
    "allocating" -> RelayCheck.Opening
    "connecting" -> RelayCheck.Connecting
    "receiving" -> RelayCheck.Receiving
    "passed" -> RelayCheck.Passed
    "no-relay" -> RelayCheck.NoRelay
    "no-route" -> RelayCheck.NoRoute
    "no-audio" -> RelayCheck.NoAudio
    "cancelled" -> RelayCheck.Stopped
    else -> RelayCheck.Unavailable
}

// Only split the two transports advertised for the very same TURN endpoint.
// Preserve all other validated lists, including TLS servers, without alteration.
internal fun relayCheckRoutes(urls: List<String>): List<List<String>> {
    if (urls.size == 2) {
        val udp = urls.firstOrNull { it.startsWith("turn:") && it.endsWith("?transport=udp") }
        if (udp != null) {
            val tcp = udp.dropLast(3) + "tcp"
            if (tcp in urls) return listOf(listOf(udp), listOf(tcp))
        }
    }
    return listOf(urls)
}

// Keep the entire exchange in a disposable WebView. No JavaScript bridge,
// media permission, navigation, external page or stored call history.
@SuppressLint("SetJavaScriptEnabled")
internal suspend fun runRelayAudioCheck(
    frame: FrameLayout,
    relay: JSONObject,
    visible: () -> Boolean,
    progress: (RelayCheck) -> Unit,
): RelayCheck = withContext(Dispatchers.Main.immediate) {
    if (!visible()) return@withContext RelayCheck.Stopped
    val context = frame.context.applicationContext
    val ready = CompletableDeferred<Boolean>()
    var gone = false
    val view = WebView(context)
    try {
        view.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            domStorageEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = false
        }
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isFocusable = false
        view.setDownloadListener { _, _, _, _, _ -> }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val file = if (request.method != "GET") null else when (request.url.toString()) {
                    DOCUMENT -> if (request.isForMainFrame) "text/html" to "index.html" else null
                    "$ORIGIN/probe.js" -> if (!request.isForMainFrame) "application/javascript" to "probe.js" else null
                    else -> null
                }
                if (file == null) return WebResourceResponse("text/plain","utf-8",404,"Not found",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
                return WebResourceResponse(file.first, "utf-8", 200, "OK",
                    mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff",
                        "Permissions-Policy" to "camera=(), microphone=(), geolocation=()"),
                    context.assets.open("messenger-check/" + file.second))
            }
            override fun onPageFinished(view: WebView, url: String) { ready.complete(url == DOCUMENT) }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                gone = true
                ready.complete(false)
                (view.parent as? ViewGroup)?.removeView(view)
                return true
            }
        }
        frame.addView(view)
        view.loadUrl(DOCUMENT)
        if (withTimeoutOrNull(6_000) { ready.await() } != true || gone || view.url != DOCUMENT)
            return@withContext RelayCheck.Unavailable
        if (!visible()) return@withContext RelayCheck.Stopped
        view.evaluateJavascript("window.relayProbe.start(" + relay.toString() + ")", null)
        // Accept only a small vocabulary. Native code never reads ICE addresses, SDP or audio data.
        repeat(70) {
            delay(220)
            if (!visible()) return@withContext RelayCheck.Stopped
            if (gone || view.url != DOCUMENT) return@withContext RelayCheck.Unavailable
            val reply = CompletableDeferred<String>()
            view.evaluateJavascript("window.relayProbe.status()") { reply.complete(it.orEmpty()) }
            val value = withTimeoutOrNull(1_000) { reply.await() } ?: return@withContext RelayCheck.Unavailable
            val state = relayCheckStep(value.removeSurrounding("\""))
            if (!state.busy) return@withContext state
            progress(state)
        }
        RelayCheck.Unavailable
    } finally {
        if (!gone) runCatching { view.evaluateJavascript("window.relayProbe?.stop()", null) }
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }
}

@Composable
internal fun RelayAudioCheckButton(owner: String, online: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var step by remember(owner) { mutableStateOf<RelayCheck?>(null) }
    var frame by remember(owner) { mutableStateOf<FrameLayout?>(null) }
    val available = online && app.calls.current == null && !app.calls.groupCallActive
    fun permitted() = available && app.calls.current == null && !app.calls.groupCallActive &&
        app.repository.state.value.userId == owner && app.repository.state.value.connection == MessengerConnection.Synced &&
        lifecycle.currentState == Lifecycle.State.RESUMED && callScreenUnlocked(context) && !app.emergency.phase().blocksMessenger
    TextButton(enabled = available, onClick = { step = RelayCheck.Ready }) { Text("Test relay audio") }
    val state = step ?: return
    DisposableEffect(lifecycle, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) step = null
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(available) { if (!available) step = null }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { step = null },
        title = { Text(state.heading) },
        text = {
            Column {
                Text(state.detail)
                if (state.busy) {
                    LinearProgressIndicator()
                    AndroidView(factory = { FrameLayout(it).also { host -> frame = host } },
                        modifier = Modifier.size(1.dp), onRelease = { if (frame === it) frame = null })
                }
            }
        },
        confirmButton = {
            if (state == RelayCheck.Ready)
                Button(onClick = { step = if (permitted()) RelayCheck.Loading else RelayCheck.Stopped }) { Text("Run test") }
            else TextButton(onClick = { step = null }) { Text(if (state.busy) "Stop" else "Done") }
        },
        dismissButton = { if (state == RelayCheck.Ready) TextButton(onClick = { step = null }) { Text("Cancel") } },
    )
    val host = frame
    if (state.busy && host != null) LaunchedEffect(owner, host, available) {
        try {
            val result = withTimeoutOrNull(41_000) {
                if (!permitted()) return@withTimeoutOrNull RelayCheck.Stopped
                val relay = withContext(Dispatchers.IO) { MessengerCallRelay(app, owner).mediaRelay() }
                    ?: return@withTimeoutOrNull RelayCheck.NoSettings
                val urls = relay.getJSONArray("urls")
                val routes = relayCheckRoutes(List(urls.length()) { urls.getString(it) })
                var outcome = RelayCheck.Unavailable
                val initialNetwork = app.calls.defaultNetwork()
                for (route in routes) {
                    if (!permitted() || step?.busy != true) return@withTimeoutOrNull RelayCheck.Stopped
                    val attempt = JSONObject(relay.toString()).put("urls", JSONArray(route))
                    outcome = runRelayAudioCheck(host, attempt, ::permitted) { if (step?.busy == true) step = it }
                    if (outcome == RelayCheck.Passed && routes.size == 2 && permitted() && step?.busy == true) {
                        app.calls.relayRoutes.heard(initialNetwork, app.calls.defaultNetwork(), route == routes.last(),
                            android.os.SystemClock.elapsedRealtime())
                    }
                    if (!outcome.tryPairedRoute()) break
                }
                outcome
            } ?: RelayCheck.Unavailable
            if (step?.busy == true) step = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (step?.busy == true) step = RelayCheck.Unavailable
        }
    }
}
