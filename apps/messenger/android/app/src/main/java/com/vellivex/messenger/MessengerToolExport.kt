package com.vellivex.messenger

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** Read only a bounded tool-generated blob. No JavaScript interface or storage credentials are exposed. */
internal class MessengerToolExport {
    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0
    private var buffer: ByteArray? = null
    fun cancel() {
        generation++
        handler.removeCallbacksAndMessages(null)
        buffer?.fill(0)
        buffer = null
    }

    fun prepare(web: WebView, tool: HardenedTool, href: String, stillCurrent: () -> Boolean,
        ready: (String, ByteArray) -> Unit, failed: () -> Unit) {
        if (buffer != null) return
        val origin = "blob:https://${tool.host}/"
        if (href.length > 180 || !href.startsWith(origin) ||
            !Regex("[a-zA-Z0-9-]{1,80}").matches(href.removePrefix(origin)) ||
            tool !in setOf(HardenedTool.Decoy, HardenedTool.CipherScanner)) { failed(); return }
        cancel()
        val expected = generation
        val expires = SystemClock.elapsedRealtime() + 30_000
        val key = JSONObject.quote("vxExport" + UUID.randomUUID().toString().replace("-", ""))
        val max = if (tool == HardenedTool.Decoy) 12 * 1024 * 1024 else MessengerCipherRelay.LIMIT * 4
        fun active(): Boolean = expected == generation && stillCurrent()
        fun finishError() {
            if (!active()) return
            web.evaluateJavascript("delete window[$key]", null)
            cancel()
            failed()
        }
        fun read(offset: Int, size: Int) {
            if (!active()) return
            if (SystemClock.elapsedRealtime() > expires) { finishError(); return }
            val end = minOf(offset + 24 * 1024, size)
            web.evaluateJavascript("btoa(String.fromCharCode(...window[$key].slice($offset, $end)))") { value ->
                if (!active()) return@evaluateJavascript
                val bytes = try { Base64.decode(value.removeSurrounding("\""), Base64.DEFAULT) } catch (_: Exception) { null }
                val target = buffer
                if (target == null || bytes == null || bytes.size != end - offset) { finishError(); return@evaluateJavascript }
                bytes.copyInto(target, offset); bytes.fill(0)
                if (end < size) { read(end, size); return@evaluateJavascript }
                web.evaluateJavascript("delete window[$key]", null)
                val valid = if (tool == HardenedTool.Decoy)
                    target.size >= 12 && String(target, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                        String(target, 8, 4, Charsets.US_ASCII) == "WAVE"
                else runCatching { MessengerCipherRelay.inspect(target.toString(Charsets.UTF_8)) }.isSuccess
                if (!valid) { finishError(); return@evaluateJavascript }
                buffer = null
                try { ready(if (tool == HardenedTool.Decoy) "vellivex-recording.wav" else "vellivex-cipher-transfer.json", target) }
                catch (_: RuntimeException) { target.fill(0); finishError() }
            }
        }
        fun poll() {
            if (!active()) return
            web.evaluateJavascript("window[$key] instanceof Uint8Array ? window[$key].length : window[$key]") { value ->
                if (!active()) return@evaluateJavascript
                val size = value.toIntOrNull()
                if (size == -1 && SystemClock.elapsedRealtime() < expires) handler.postDelayed({ poll() }, 60)
                else if (size != null && size in 1..max) { buffer = ByteArray(size); read(0, size) }
                else finishError()
            }
        }
        web.evaluateJavascript("""(() => {
            window[$key] = -1;
            fetch(${JSONObject.quote(href)}).then(r => r.blob()).then(async b => {
              if (b.size < 1 || b.size > $max) throw new Error();
              window[$key] = new Uint8Array(await b.arrayBuffer());
            }).catch(() => { window[$key] = 0; });
        })()""") { poll() }
    }
}

internal fun saveToolExport(context: Context, uri: Uri?, bytes: ByteArray, notice: (String) -> Unit) {
    if (uri == null || !isExternalToolDocument(context, uri)) { bytes.fill(0); return }
    CoroutineScope(Dispatchers.Main.immediate).launch {
        val saved = withContext(Dispatchers.IO) {
            try {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                true
            } catch (_: Exception) { false } finally { bytes.fill(0) }
        }
        notice(if (saved) "File saved." else "Couldn’t save this file.")
    }
}
