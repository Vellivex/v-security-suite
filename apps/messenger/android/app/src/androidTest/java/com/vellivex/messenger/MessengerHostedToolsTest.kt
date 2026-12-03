package com.vellivex.messenger

import android.Manifest
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.webkit.PermissionRequest
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual account WebViews, trusted HTTPS document origins, local fixture HTML and zero network loads. */
@SdkSuppress(minSdkVersion = 30)
@RunWith(AndroidJUnit4::class)
class MessengerHostedToolsTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val sensorPermissions = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val owner = "@hosted-${UUID.randomUUID()}:fixture.test"
    private lateinit var frame: FrameLayout

    private class Opened(val page: HardenedToolPage, val web: WebView, val blocked: AtomicBoolean)

    private fun prepare() {
        check(Build.HARDWARE in setOf("goldfish", "ranchu")) { "Use a fresh emulator with virtual sensors" }
        compose.setContent {
            AndroidView(factory = { ctx -> FrameLayout(ctx).also { frame = it } }, modifier = Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        compose.runOnUiThread { assertTrue("AndroidX per-owner profiles required", supportsHardenedWebProfiles()) }
    }

    private fun open(
        tool: HardenedTool,
        content: String,
        account: String = owner,
        media: (HardenedToolPage, PermissionRequest) -> Unit = { _, r -> r.deny() },
        pick: (HardenedToolPage, Array<String>) -> Unit = { _, _ -> fail("Unexpected chooser") }
    ): Opened {
        val page = HardenedToolPage(account, tool)
        val blocked = AtomicBoolean()
        val failed = AtomicBoolean()
        val finished = CountDownLatch(1)
        lateinit var web: WebView
        compose.runOnUiThread {
            web = page.create(frame.context,
                onLoading = { if (!it) finished.countDown() },
                onError = { failed.set(true); finished.countDown() }, blocked = { blocked.set(true) },
                media = { media(page, it) }, cancelMedia = {}, pick = { pick(page, it) },
                export = { _, _ -> fail("Unexpected export") })
            web.settings.blockNetworkLoads = true
            frame.addView(web)
            page.resume()
            val document = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                <style>body{margin:0}button,input{height:68px;width:100%}</style>$content"""
            web.loadDataWithBaseURL(tool.entryUrl, document, "text/html", "UTF-8", tool.entryUrl)
        }
        assertTrue("Timed out loading ${tool.name}", finished.await(15, TimeUnit.SECONDS))
        assertFalse("Could not open ${tool.name} fixture", failed.get())
        assertEquals("true", js(web, "isSecureContext && document.readyState === 'complete'"))
        compose.runOnUiThread { assertTrue(page.activeDocument()); assertEquals(tool.entryUrl, page.url()) }
        return Opened(page, web, blocked)
    }

    private fun close(open: Opened) = compose.runOnUiThread { open.page.close() }

    private fun js(web: WebView, script: String): String {
        val done = CountDownLatch(1)
        val value = AtomicReference("")
        instrumentation.runOnMainSync { web.evaluateJavascript(script) { value.set(it); done.countDown() } }
        assertTrue("WebView script callback", done.await(5, TimeUnit.SECONDS))
        return value.get()
    }

    private fun firstButton(open: Opened) {
        val point = IntArray(2)
        compose.runOnUiThread {
            open.web.getLocationOnScreen(point)
            point[0] += open.web.width / 2
            point[1] += (24 * open.web.resources.displayMetrics.density).toInt()
        }
        val started = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, point[0].toFloat(), point[1].toFloat(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private fun outcome(open: Opened): String {
        val deadline = SystemClock.elapsedRealtime() + 35_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val value = js(open.web, "document.body.dataset.result || null")
            if (value != "null") return value
            SystemClock.sleep(80)
        }
        throw AssertionError("Timed out waiting for ${open.page.url()}")
    }

    @Test fun allHostedEntriesOpenInTheirOwnWorkspaceAndRetainOnlyTheOwnersState() {
        prepare()
        val hosted = HardenedTool.entries.filter { it.host != null }
        assertEquals(8, hosted.size)
        val key = "test-${UUID.randomUUID()}"
        val other = "@other-${UUID.randomUUID()}:fixture.test"
        for (tool in hosted) {
            val marker = JSONObject.quote(tool.name)
            val field = JSONObject.quote("$key-${tool.name}")
            val doc = "<button onclick='localStorage.setItem($field,$marker);document.body.dataset.result=localStorage.getItem($field)'>Save local marker</button>"
            var current = open(tool, doc)
            try {
                firstButton(current)
                assertEquals(marker, outcome(current))
                js(current.web, "location.assign('https://outside.invalid/unavailable')")
                compose.waitUntil(5_000) { current.blocked.get() }
                assertEquals(JSONObject.quote(tool.entryUrl), js(current.web, "location.href"))
            } finally { close(current) }
            current = open(tool, "<p>Other account</p>", other)
            try { assertEquals("Other owner saw ${tool.name} storage", "null", js(current.web, "localStorage.getItem($field)")) }
            finally { close(current) }
            current = open(tool, "<p>Reopened</p>")
            try {
                assertEquals(marker, js(current.web, "localStorage.getItem($field)"))
                js(current.web, "localStorage.removeItem($field)")
            } finally { close(current) }
        }
    }

    @Test fun approvedVirtualMicrophoneAndCameraAcquireAndReleaseRealTracksOnlyForPermittedTools() {
        prepare()
        for ((tool, kind) in listOf(HardenedTool.CipherScanner to "video", HardenedTool.Call to "audio",
            HardenedTool.Decoy to "audio", HardenedTool.Mail to "audio")) {
            val permitted = tool != HardenedTool.Mail
            val requests = AtomicReference<List<String>>(emptyList())
            val doc = """<button id="capture">Acquire test track</button><script>
                document.querySelector('#capture').onclick=async()=>{
                  try {
                    const s=await navigator.mediaDevices.getUserMedia({$kind:true});
                    const t=s.getTracks()[0], observed=t.kind+'-'+t.readyState;
                    s.getTracks().forEach(track=>track.stop());
                    document.body.dataset.result=observed+'-'+t.readyState;
                  } catch(e) { document.body.dataset.result=e.name; }
                };
            </script>"""
            val open = open(tool, doc, media = { page, request ->
                assertTrue(page.activeDocument())
                requests.set(request.resources.toList())
                page.finishMedia(request, permitted)
            })
            try {
                firstButton(open)
                if (permitted) {
                    assertEquals(tool.name, JSONObject.quote("$kind-live-ended"), outcome(open))
                    val expected = if (kind == "video") PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        else PermissionRequest.RESOURCE_AUDIO_CAPTURE
                    assertEquals(tool.name, listOf(expected), requests.get())
                    compose.runOnUiThread { assertTrue(open.page.mediaGranted) }
                } else {
                    assertEquals(JSONObject.quote("NotAllowedError"), outcome(open))
                    assertTrue(requests.get().isEmpty())
                }
            } finally { close(open) }
        }
    }

    @Test fun fileInputsReceiveOnlyTheSelectedExternalFileWithTheAllowedType() {
        prepare()
        val resolver = context.contentResolver
        for ((tool, mime) in listOf(HardenedTool.CipherScanner to "application/json", HardenedTool.Decoy to "audio/wav")) {
            val bytes = if (tool == HardenedTool.CipherScanner) """{"fixture":"local-only"}""".toByteArray()
                else byteArrayOf(82, 73, 70, 70, 36, 0, 0, 0, 87, 65, 86, 69)
            val name = "fixture-${UUID.randomUUID()}." + if (tool == HardenedTool.CipherScanner) "json" else "wav"
            val row = requireNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
            try {
                requireNotNull(resolver.openOutputStream(row)).use { it.write(bytes) }
                assertEquals(1, resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
                val allowed = if (tool == HardenedTool.Decoy) "audio/*" else "application/json"
                val types = AtomicReference<List<String>>(emptyList())
                val doc = """<input type="file" accept="$allowed"><script>
                    document.querySelector('input').onchange=async event=>{
                      const f=event.target.files[0];
                      try {document.body.dataset.result=f.type+':'+Array.from(new Uint8Array(await f.arrayBuffer())).join(',');}
                      catch(e){document.body.dataset.result=e.name;}
                    };
                </script>"""
                val open = open(tool, doc, pick = { page, requested ->
                    types.set(requested.toList())
                    // Android's ordinary content provider hands the real file back through this same callback.
                    page.fileChosen(context, row)
                })
                try {
                    firstButton(open)
                    assertEquals(tool.name, JSONObject.quote("$mime:" + bytes.joinToString(",") { (it.toInt() and 255).toString() }), outcome(open))
                    assertEquals(tool.name, listOf(allowed), types.get())
                } finally { close(open) }
            } finally { resolver.delete(row, null, null) }
        }
    }
}
