package com.vellivex.messenger

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

/**
 * Android's picker can stop and lock Messenger. Keep only the bounded, user-requested transfer
 * across that transition; destroy the page. No chosen file is read until the same user unlocks.
 */
internal class ToolFileRequest(val owner: String, val tool: HardenedTool, val export: ByteArray? = null) {
    val key = "vellivex.tool.file." + java.util.UUID.randomUUID()
}
internal class ToolFileResult(val request: ToolFileRequest, val uri: Uri?)

internal class MessengerToolFileState : ViewModel() {
    private val handler = Handler(Looper.getMainLooper())
    var waiting: ToolFileRequest? = null
        private set
    var result by mutableStateOf<ToolFileResult?>(null)
        private set
    private val expire = Runnable { clear() }

    fun begin(request: ToolFileRequest) {
        clear()
        waiting = request
        handler.postDelayed(expire, 10 * 60_000L)
    }
    fun complete(request: ToolFileRequest, uri: Uri?) {
        if (waiting !== request) return
        waiting = null
        result = ToolFileResult(request, uri)
    }
    fun take(expected: ToolFileResult): Boolean {
        if (result !== expected) return false
        result = null
        handler.removeCallbacks(expire)
        return true
    }
    fun clear() {
        handler.removeCallbacks(expire)
        waiting?.export?.fill(0)
        result?.request?.export?.fill(0)
        waiting = null
        result = null
    }
    override fun onCleared() = clear()
}

internal class MessengerToolFilePickers(private val activity: ComponentActivity, private val current: () -> MessengerToolFileState?) {
    private var registration: ActivityResultLauncher<*>? = null
    val state get() = current()

    private fun <T> register(request: ToolFileRequest, contract: ActivityResultContract<T, Uri?>): ActivityResultLauncher<T> {
        detach()
        return activity.activityResultRegistry.register(request.key, contract) { uri ->
            current()?.complete(request, uri)
            detach()
        }.also { launcher ->
            // register() may synchronously deliver a previously completed Android result.
            if (current()?.waiting === request) registration = launcher else launcher.unregister()
        }
    }
    fun detach() {
        registration?.unregister()
        registration = null
    }
    private fun destination(tool: HardenedTool) = ActivityResultContracts.CreateDocument(
        if (tool == HardenedTool.Decoy) "audio/wav" else "application/json")
    fun restorePending() {
        val request = current()?.waiting ?: return
        if (request.export == null) register(request, ActivityResultContracts.OpenDocument())
        else register(request, destination(request.tool))
    }
    fun pick(owner: String, tool: HardenedTool, mime: Array<String>) {
        val state = checkNotNull(current())
        val request = ToolFileRequest(owner, tool)
        state.begin(request)
        try { register(request, ActivityResultContracts.OpenDocument()).launch(mime) }
        catch (e: RuntimeException) { detach(); state.clear(); throw e }
    }
    fun export(owner: String, tool: HardenedTool, filename: String, bytes: ByteArray) {
        val state = checkNotNull(current())
        val request = ToolFileRequest(owner, tool, bytes)
        state.begin(request)
        try { register(request, destination(tool)).launch(filename) }
        catch (e: RuntimeException) { detach(); state.clear(); throw e }
    }
}
