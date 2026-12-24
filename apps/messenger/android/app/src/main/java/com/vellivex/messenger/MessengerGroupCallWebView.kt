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

internal const val GROUP_VOICE_UNAVAILABLE =
    "Your voice effect is unavailable. Check Hardened access or choose Original in voice settings before calling."
internal const val GROUP_MASK_UNAVAILABLE =
    "The saved camera setting is unavailable. Check Hardened and camera settings, or join without your camera."

internal fun groupMaskOnStart(context: Context, owner: String): Boolean? = try {
    MessengerVoiceSettings(context).maskOnStart(owner).takeIf { masked ->
        !masked || MessengerHardenedAccess(context).validUntil(owner) != null
    }
} catch (_: Exception) { null }

// Always use the call type the member reviewed, including when their own
// camera stays off in a video call. A corrupt choice or an expired entitlement
// must never start an unmodified microphone.
internal fun groupVoiceEffect(context: Context, owner: String, video: Boolean): MessengerVoiceEffect? = try {
    val use = if (video) VoiceUse.VideoCall else VoiceUse.VoiceCall
    MessengerVoiceSettings(context).read(owner, use).takeIf {
        it == MessengerVoiceEffect.Original || MessengerHardenedAccess(context).validUntil(owner) != null
    }
} catch (_: Exception) { null }

internal class MessengerGroupCallWebView(val video:Boolean,private val stateChanged:(String)->Unit,private val failed:()->Unit,
    private val reduceVideo: Boolean = false, private val protectionFailed: () -> Unit = failed,
    private val voice: MessengerVoiceEffect = MessengerVoiceEffect.Original,
    private val voiceAllowed: () -> Boolean = { voice == MessengerVoiceEffect.Original },
    private val voiceFailed: () -> Unit = failed,
    private val maskOnStart: Boolean = false,
    private val maskAllowed: () -> Boolean = { !maskOnStart },
    private val maskFailed: () -> Unit = failed) {
    val events = MessengerLiveCallEvents()
    var speaker by mutableIntStateOf(-1)
        private set
    val ready=CompletableDeferred<Unit>()
    val contribution=CompletableDeferred<JSONObject>()
    val verified=CompletableDeferred<Unit>()
    val linksReady=CompletableDeferred<Unit>()
    val outgoing=Channel<JSONObject>(6)
    private val main=Handler(Looper.getMainLooper())
    @Volatile private var captureAllowed=false
    @Volatile private var closed=false
    private val movingMasks = CallMaskTracking()
    private val page=MessengerGroupCallPage(video,"messenger-group-call","group.html",setOf("group.mjs","protocol.mjs","mesh.mjs"),
        "MessengerGroupCall",{captureAllowed && voiceAllowed() && maskAllowed()},{failed()})

    val overlay = VideoOverlay(ready, page::run)

    @Keep
    internal inner class Bridge {
        private fun whenOpen(block:()->Unit){main.post { if(!closed) block() }}
        @JavascriptInterface fun trackMask(width: Int, height: Int, setup: String, luma: String): String =
            if (setup == "clear" || (captureAllowed && !closed && maskOnStart))
                movingMasks.process(width,height,setup,luma) else ""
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
        @JavascriptInterface fun voiceFailure()=whenOpen { voiceFailed() }
        @JavascriptInterface fun maskFailure()=whenOpen { maskFailed() }
    }
    fun create(context:Context)=page.create(context,Bridge())
    fun command(op:String, data:JSONObject=JSONObject()) {
        if(!closed) page.run("window.groupCommand(${JSONObject.quote(data.put("op",op).toString())})")
    }
    fun allowCapture() {
        check(!closed && !captureAllowed && verified.isCompleted)
        if (!voiceAllowed()) {
            voiceFailed()
            close()
            return
        }
        if (!maskAllowed()) {
            maskFailed()
            close()
            return
        }
        captureAllowed=true
        command("start", JSONObject().put("reduceVideo", video && reduceVideo).put("voiceEffect", voice.name)
            .put("maskOnStart", video && maskOnStart))
    }
    fun close() {
        if(closed)return
        closed=true
        captureAllowed=false
        movingMasks.close()
        speaker=-1
        page.close("""if(window.groupCommand) window.groupCommand('{"op":"stop"}')""")
        ready.cancel();contribution.cancel();verified.cancel();linksReady.cancel();outgoing.close()
    }
}
