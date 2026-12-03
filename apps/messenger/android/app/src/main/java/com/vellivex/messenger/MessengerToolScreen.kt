package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** No Matrix credential, native JavaScript interface or platform-wide cookie jar enters these pages. */
@Composable
internal fun MessengerToolScreen(userId: String, tool: HardenedTool, onBack: () -> Unit) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(attempt) { mutableStateOf(false) }
    var loading by remember(attempt) { mutableStateOf(true) }
    var status by remember(attempt) { mutableStateOf("") }
    var mediaRequest by remember(attempt) { mutableStateOf<PermissionRequest?>(null) }
    var awaitingAndroid by remember(attempt) { mutableStateOf(false) }
    val page = remember(userId, tool, attempt) { HardenedToolPage(userId, tool) }
    val supported = remember { supportsHardenedWebProfiles() }
    var offerSignIn by remember(page) { mutableStateOf(false) }
    var consent by remember(page) { mutableStateOf(false) }
    var email by remember(page) { mutableStateOf("") }
    var checking by remember(page) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()


    fun finishPermission(request: PermissionRequest, allow: Boolean) {
        val permitted = allow && page.activeDocument() && tool.allowsMediaOrigin(request.origin.toString(), page.url()) &&
            mediaRequest === request && request.resources.all { resource ->
                val permission = tool.permission(resource) ?: return@all false
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            }
        if (mediaRequest === request) {
            mediaRequest = null
            awaitingAndroid = false
            page.finishMedia(request, permitted)
        }
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        mediaRequest?.let { finishPermission(it, result.values.all { allowed -> allowed }) }
    }
    val files = (androidx.activity.compose.LocalActivity.current as? MainActivity)?.toolFilePickers
    val returned = files?.state?.result
    LaunchedEffect(returned, loading) {
        val item = returned ?: return@LaunchedEffect
        if (item.request.owner != userId || item.request.tool != tool) return@LaunchedEffect
        val bytes = item.request.export
        if (bytes != null) {
            if (files?.state?.take(item) == true) saveToolExport(context, item.uri, bytes) { status = it }
        } else if (page.hasChooser || item.uri == null) {
            if (files?.state?.take(item) == true) page.fileChosen(context, item.uri)
        } else if (!loading) {
            status = "Your file is ready. Tap the tool’s import button to use it."
        }
    }
    LifecycleResumeEffect(page) {
        page.resume()
        onPauseOrDispose { page.pause() }
    }
    LifecycleStartEffect(page) {
        onStopOrDispose {
            if (page.mediaGranted) { page.close(); failed = true }
        }
    }
    DisposableEffect(page) {
        onDispose {
            mediaRequest = null
            page.close()
        }
    }
    LaunchedEffect(failed) { if (failed) page.close() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack) { Text("Back to tools") }
            Text(tool.title.substringBefore(" ·"), modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium)
        }
        if (offerSignIn && !failed) TextButton(onClick = { consent = true }, enabled = !checking) {
            Text(if (checking) "Checking Messenger sign-in…" else "Use Messenger sign-in")
        }
        if (!supported) {
            Text("Update Android System WebView to use this tool in your private Messenger profile.", Modifier.padding(16.dp))
        } else if (failed) {
            val message = if (HardenedProfileJournal(context.noBackupFilesDir).pending)
                "Restart your phone to finish clearing the previous tool session, then open this tool again."
            else "Couldn’t open this tool. Check your connection and Android System WebView."
            Text(message, Modifier.padding(16.dp))
            TextButton(onClick = { attempt++ }) { Text("Try again") }
        } else {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status, modifier = Modifier.padding(horizontal = 12.dp))
            key(page) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
                    android.widget.FrameLayout(ctx).apply {
                        try {
                            val web = page.create(ctx,
                                onLoading = { busy ->
                                    loading = busy
                                    if (busy) status = ""
                                    offerSignIn = !busy && nativeToolFlowId(page.url()) != null
                                },
                                onError = { failed = true },
                                blocked = { status = "This action is unavailable in this tool." },
                                media = { request ->
                                    mediaRequest = request
                                    awaitingAndroid = false
                                },
                                cancelMedia = { request ->
                                    if (mediaRequest === request) { mediaRequest = null; awaitingAndroid = false }
                                },
                                pick = { mime ->
                                    val pickers = checkNotNull(files)
                                    val item = pickers.state?.result
                                    if (item != null && item.request.owner == userId && item.request.tool == tool &&
                                        item.request.export == null && pickers.state?.take(item) == true) {
                                        page.fileChosen(ctx, item.uri)
                                        status = ""
                                    } else pickers.pick(userId, tool, mime)
                                },
                                export = { name, bytes -> checkNotNull(files).export(userId, tool, name, bytes) })
                            addView(web)
                            web.loadUrl(tool.entryUrl)
                        } catch (_: Exception) { failed = true; page.close() }
                    }
                })
            }
        }
    }
    if (consent) AlertDialog(onDismissRequest = { consent = false; email = "" },
        title = { Text("Use Messenger sign-in") },
        text = { Column {
            Text("Enter your Messenger email to link its verified account to your existing Vellivex tools account on this phone. The tools service will check that both accounts belong to that email.")
            OutlinedTextField(email, { email = it.take(254) }, singleLine = true, label = { Text("Messenger email") })
        } },
        confirmButton = { TextButton(enabled = email.isNotBlank(), onClick = {
            val address = email.trim()
            email = ""
            consent = false
            val flow = page.signInFlow()
            if (flow == null) status = "Wait for the sign-in page to finish loading, or use its email code."
            else {
                checking = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { MessengerHardenedAccess(context).authorizeTool(userId, address, flow) }
                        if (page.refreshSignIn(flow)) status = "Choose Open on the sign-in page to continue."
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { status = "Messenger sign-in is unavailable for this account. Use the email code on the page." }
                    finally { checking = false }
                }
            }
        }) { Text("Link and continue") } },
        dismissButton = { TextButton(onClick = { consent = false; email = "" }) { Text("Cancel") } })
    mediaRequest?.takeIf { !awaitingAndroid }?.let { request ->
        val names = request.resources.mapNotNull(tool::permission)
        val label = if (names.contains(Manifest.permission.CAMERA)) "camera" else "microphone"
        AlertDialog(onDismissRequest = { finishPermission(request, false) },
            title = { Text("Allow $label access?") }, text = { Text("${tool.title.substringBefore(" ·")} wants to use your $label.") },
            confirmButton = { TextButton(onClick = {
                val missing = names.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) finishPermission(request, true)
                else { awaitingAndroid = true; permissions.launch(missing.toTypedArray()) }
            }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { finishPermission(request, false) }) { Text("Deny") } })
    }
}

private fun HardenedTool.permission(resource: String): String? = when {
    audioCapture && resource == PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
    videoCapture && resource == PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
    else -> null
}

internal class HardenedToolPage(private val userId: String, private val tool: HardenedTool) {
    private var view: WebView? = null
    private var activeRequest: PermissionRequest? = null
    private var onRequestCanceled: ((PermissionRequest) -> Unit)? = null
    var mediaGranted = false
        private set
    private var visible = false
    private var dead = false
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var documentEpoch = 0
    val hasChooser: Boolean get() = chooser != null
    private var selectedAt = 0
    private val exports = MessengerToolExport()
    fun finishMedia(request: PermissionRequest, allow: Boolean) {
        if (activeRequest !== request) return
        activeRequest = null
        if (allow) { mediaGranted = true; request.grant(request.resources) } else request.deny()
    }
    private fun abandonRequest() {
        activeRequest?.let { request ->
            activeRequest = null
            request.deny()
            onRequestCanceled?.invoke(request)
        }
    }
    fun url() = view?.url.orEmpty()
    fun signInFlow(): MessengerToolFlow? = if (dead || !visible) null else view?.let { profileToolFlow(it, tool) }
    fun refreshSignIn(flow: MessengerToolFlow): Boolean {
        if (dead || !visible || nativeToolFlowId(url()) != flow.id) return false
        view?.reload()
        return true
    }

    fun activeDocument() = !dead && visible && tool.isToolDocument(url())
    fun pause() { visible = false; if (!dead) view?.onPause() }
    fun resume() { visible = true; if (!dead) view?.onResume() }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context, onLoading: (Boolean) -> Unit, onError: () -> Unit, blocked: () -> Unit,
        media: (PermissionRequest) -> Unit, cancelMedia: (PermissionRequest) -> Unit,
        pick: (Array<String>) -> Unit, export: (String, ByteArray) -> Unit): WebView = WebView(context).apply {
        view = this
        onRequestCanceled = cancelMedia
        attachHardenedWebProfile(this, userId)
        registerHardenedPage(this@HardenedToolPage)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setGeolocationEnabled(false)
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportMultipleWindows(true) // No onCreateWindow: refuse popup-based navigation.
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.mediaPlaybackRequiresUserGesture = true
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean {
                val target = request.url.toString()
                val allowed = if (request.isForMainFrame) tool.allowsDocument(target) else tool.allowsFrame(target)
                if (!allowed && request.isForMainFrame) blocked()
                return !allowed
            }

            override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse? {
                val target = request.url.toString()
                val allowed = if (request.isForMainFrame) tool.allowsDocument(target) else tool.allowsResource(target)
                return if (allowed) null else WebResourceResponse("text/plain", "UTF-8", 403, "Blocked",
                    mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(web: WebView, target: String, favicon: android.graphics.Bitmap?) {
                documentEpoch++
                abandonRequest()
                clearChooser()
                exports.cancel()
                if (!tool.allowsDocument(target)) { web.stopLoading(); onError(); return }
                onLoading(true)
            }
            override fun onPageFinished(web: WebView, target: String) {
                if (!dead && tool.allowsDocument(target)) onLoading(false)
            }
            override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onError()
            }
            override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
                dead = true
                close()
                onError()
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val allowed = activeDocument() && tool.allowsMediaOrigin(request.origin.toString(), url.orEmpty()) &&
                    request.resources.isNotEmpty() && request.resources.all { tool.permission(it) != null }
                if (allowed) {
                    abandonRequest()
                    activeRequest = request
                    media(request)
                } else request.deny()
            }
            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (activeRequest === request) { activeRequest = null; cancelMedia(request) }
            }
            override fun onShowFileChooser(web: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                clearChooser()
                val types = when (tool) {
                    HardenedTool.Decoy -> arrayOf("audio/*")
                    HardenedTool.CipherScanner -> arrayOf("application/json")
                    else -> emptyArray()
                }
                if (activeDocument() && types.isNotEmpty() && params.mode == FileChooserParams.MODE_OPEN) {
                    chooser = callback
                    selectedAt = documentEpoch
                    try { pick(types) } catch (_: RuntimeException) { clearChooser(); blocked() }
                } else { callback.onReceiveValue(null); blocked() }
                return true
            }
        }
        setDownloadListener { href, _, _, _, _ ->
            if (activeDocument()) exports.prepare(this, tool, href,
                stillCurrent = { activeDocument() }, ready = export, failed = blocked)
        }
    }

    fun fileChosen(context: Context, uri: Uri?) {
        val candidate = uri?.takeIf {
            if (dead || selectedAt != documentEpoch || !tool.isToolDocument(url()) ||
                !isExternalToolDocument(context, it)) return@takeIf false
            val mime = try { context.contentResolver.getType(it) } catch (_: RuntimeException) { null }
            tool == HardenedTool.Decoy && mime?.startsWith("audio/") == true ||
                tool == HardenedTool.CipherScanner && mime == "application/json"
        }
        val callback = chooser
        chooser = null
        callback?.onReceiveValue(candidate?.let { arrayOf(it) })
    }
    private fun clearChooser() { val pending = chooser; chooser = null; pending?.onReceiveValue(null) }
    fun close() {
        unregisterHardenedPage(this)
        val old = view
        view = null
        abandonRequest()
        onRequestCanceled = null
        clearChooser()
        exports.cancel()
        if (old != null) {
            if (!dead) { old.stopLoading(); old.onPause() }
            (old.parent as? ViewGroup)?.removeView(old)
            old.destroy()
        }
        dead = true
    }
}

/** A picker may return a URI served by the app itself. Never hand that capability to remote pages. */
internal fun isExternalToolDocument(context: Context, uri: Uri): Boolean {
    if (uri.scheme != "content" || uri.userInfo != null) return false
    val authority = uri.authority ?: return false
    val provider = context.packageManager.resolveContentProvider(authority, 0)
    return !authority.startsWith(context.packageName) && (provider == null || provider.applicationInfo.uid != context.applicationInfo.uid)
}
