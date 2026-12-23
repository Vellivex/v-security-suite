package com.vellivex.messenger

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import androidx.annotation.Keep
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

internal class MessengerGroupCallWebView(val video:Boolean,private val stateChanged:(String)->Unit,private val failed:()->Unit,
    private val reduceVideo: Boolean = false, private val protectionFailed: () -> Unit = failed) {
    val events = MessengerLiveCallEvents()
    var speaker by mutableIntStateOf(-1)
        private set
    val ready=CompletableDeferred<Unit>()
    val contribution=CompletableDeferred<JSONObject>()
    val verified=CompletableDeferred<Unit>()
    val linksReady=CompletableDeferred<Unit>()
    val outgoing=Channel<JSONObject>(6)
    private val main=Handler(Looper.getMainLooper())
    private var captureAllowed=false
    private var closed=false
    private val page=MessengerGroupCallPage(video,"messenger-group-call","group.html",setOf("group.mjs","protocol.mjs","mesh.mjs"),
        "MessengerGroupCall",{captureAllowed},{failed()})

    val overlay = VideoOverlay(ready, page::run)

    @Keep
    internal inner class Bridge {
        private fun whenOpen(block:()->Unit){main.post { if(!closed) block() }}
        @JavascriptInterface fun toggleVideoControls() = whenOpen { if (captureAllowed) overlay.tap() }
        @JavascriptInterface fun callActivity(seat:Int,value:String) {
            if (seat in 0..1 && value.length <= 6) whenOpen { if (captureAllowed) events.receive(seat, value) }
        }
        @JavascriptInterface fun activeSpeaker(seat:Int) {
            if (seat in -1..1) whenOpen { if (captureAllowed) speaker = seat }
        }
        @JavascriptInterface fun ready()=whenOpen { ready.complete(Unit) }
        @JavascriptInterface fun contribution(raw:String)=whenOpen {
            if(raw.length !in 1..8192 || contribution.isCompleted) failed()
            else runCatching { JSONObject(raw) }.onSuccess { contribution.complete(it) }.onFailure { failed() }
        }
        @JavascriptInterface fun verified()=whenOpen { verified.complete(Unit) }
        @JavascriptInterface fun linksReady()=whenOpen { if(captureAllowed) linksReady.complete(Unit) }
        @JavascriptInterface fun status(value:String)=whenOpen {
            if(captureAllowed && value in setOf("connected","connecting")) stateChanged(value)
        }
        @JavascriptInterface fun send(raw:String)=whenOpen {
            if(!captureAllowed || raw.length !in 1..98_000) failed()
            else runCatching { JSONObject(raw) }.onSuccess { if(!outgoing.trySend(it).isSuccess) failed() }.onFailure { failed() }
        }
        @JavascriptInterface fun failed()=whenOpen { this@MessengerGroupCallWebView.failed.invoke() }
        @JavascriptInterface fun protectionFailure()=whenOpen { protectionFailed() }
    }
    fun create(context:Context)=page.create(context,Bridge())
    fun command(op:String, data:JSONObject=JSONObject()) {
        if(!closed) page.run("window.groupCommand(${JSONObject.quote(data.put("op",op).toString())})")
    }
    fun allowCapture() {
        check(!closed && !captureAllowed && verified.isCompleted)
        captureAllowed=true
        command("start", JSONObject().put("reduceVideo", video && reduceVideo))
    }
    fun close() {
        if(closed)return
        closed=true
        captureAllowed=false
        speaker=-1
        page.close("""if(window.groupCommand) window.groupCommand('{"op":"stop"}')""")
        ready.cancel();contribution.cancel();verified.cancel();linksReady.cancel();outgoing.close()
    }
}
