package com.vellivex.messenger

import android.Manifest
import android.content.ContentValues
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.PermissionRequest
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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
import org.json.JSONTokener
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
            frame.addView(web)
            page.resume()
            val document = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                <style>body{margin:0}button,input{height:68px;width:100%}</style>$content"""
            // loadDataWithBaseURL can leave WebView's document with an opaque origin. Use the
            // production HTTPS navigation and client callbacks. Only the network response is local.
            val production = web.webViewClient
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    production.shouldOverrideUrlLoading(view, request)

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    production.shouldInterceptRequest(view, request)?.let { return it }
                    if (request.isForMainFrame && request.method == "GET" && request.url.toString() == tool.entryUrl) {
                        return WebResourceResponse("text/html", "UTF-8", document.byteInputStream())
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Fixture unavailable",
                        emptyMap(), ByteArray(0).inputStream())
                }

                override fun onPageStarted(view: WebView, url: String, icon: android.graphics.Bitmap?) =
                    production.onPageStarted(view, url, icon)
                override fun onPageFinished(view: WebView, url: String) = production.onPageFinished(view, url)
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
                    production.onReceivedError(view, request, error)
            }
            web.loadUrl(tool.entryUrl)
        }
        assertTrue("Timed out loading ${tool.name}", finished.await(15, TimeUnit.SECONDS))
        assertFalse("Could not open ${tool.name} fixture", failed.get())
        assertEquals("Loaded the tool's HTTPS document", tool.entryUrl, js(web, "location.href"))
        assertEquals("Browser granted the tool a secure context", true, js(web, "window.isSecureContext"))
        assertEquals("Document finished loading", "complete", js(web, "document.readyState"))
        compose.runOnUiThread { assertTrue(page.activeDocument()); assertEquals(tool.entryUrl, page.url()) }
        return Opened(page, web, blocked)
    }

    private fun close(open: Opened) = compose.runOnUiThread { open.page.close() }

    private fun js(web: WebView, script: String): Any? {
        val done = CountDownLatch(1)
        val value = AtomicReference<String?>()
        instrumentation.runOnMainSync { web.evaluateJavascript(script) { value.set(it); done.countDown() } }
        assertTrue("WebView script callback", done.await(5, TimeUnit.SECONDS))
        val encoded = value.get() ?: return null
        return JSONTokener(encoded).nextValue().takeUnless { it === JSONObject.NULL }
    }

    private fun tapControl(open: Opened, selector: String) {
        val web = open.web
        val target = JSONObject.quote(selector)
        js(web, "document.querySelector($target).scrollIntoView({block:'center'})")
        val committed = CountDownLatch(1)
        compose.runOnUiThread {
            assertTrue("Tool WebView is visible", web.isShown && web.hasWindowFocus())
            web.requestFocus()
            web.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = committed.countDown()
            })
        }
        assertTrue("Renderer committed $selector", committed.await(8, TimeUnit.SECONDS))
        val bounds = js(web, """
            (() => {
              const control=document.querySelector($target), rect=control.getBoundingClientRect();
              const x=rect.left+rect.width/2, y=rect.top+rect.height/2;
              if (rect.width<=0 || rect.height<=0 || document.elementFromPoint(x,y)!==control) return null;
              return {x, y, viewportWidth: innerWidth};
            })()
        """.trimIndent()) as? JSONObject ?: throw AssertionError("$selector is hidden or covered")
        val point = IntArray(2)
        compose.runOnUiThread {
            web.getLocationOnScreen(point)
            val pixelsPerCssPixel = web.width / bounds.getDouble("viewportWidth")
            point[0] += (bounds.getDouble("x") * pixelsPerCssPixel).toInt()
            point[1] += (bounds.getDouble("y") * pixelsPerCssPixel).toInt()
        }
        val started = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, point[0].toFloat(), point[1].toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private fun outcome(open: Opened, details: () -> String = { "" }): String {
        val deadline = SystemClock.elapsedRealtime() + 35_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val value = js(open.web, "document.body.dataset.result || null")
            if (value is String) return value
            SystemClock.sleep(80)
        }
        val state = js(open.web, """({origin:location.origin, phase:document.body.dataset.phase || '',
            ready:document.readyState, visible:document.visibilityState, focused:document.hasFocus()})""")
        throw AssertionError("Timed out waiting for hosted tool result: $state ${details()}")
    }

    @Test fun allHostedEntriesOpenInTheirOwnWorkspaceAndRetainOnlyTheOwnersState() {
        prepare()
        val hosted = HardenedTool.entries.filter { it.host != null }
        assertEquals(8, hosted.size)
        val key = "test-${UUID.randomUUID()}"
        val other = "@other-${UUID.randomUUID()}:fixture.test"
        for (tool in hosted) {
            val marker = tool.name
            val field = JSONObject.quote("$key-${tool.name}")
            val doc = "<button onclick='localStorage.setItem($field,${JSONObject.quote(marker)});document.body.dataset.result=localStorage.getItem($field)'>Save local marker</button>"
            var current = open(tool, doc)
            try {
                tapControl(current, "button")
                assertEquals(marker, outcome(current))
                js(current.web, "location.assign('https://outside.invalid/unavailable')")
                compose.waitUntil(5_000) { current.blocked.get() }
                assertEquals(tool.entryUrl, js(current.web, "location.href"))
            } finally { close(current) }
            current = open(tool, "<p>Other account</p>", other)
            try { assertEquals("Other owner saw ${tool.name} storage", null, js(current.web, "localStorage.getItem($field)")) }
            finally { close(current) }
            current = open(tool, "<p>Reopened</p>")
            try {
                assertEquals(marker, js(current.web, "localStorage.getItem($field)"))
                js(current.web, "localStorage.removeItem($field)")
            } finally { close(current) }
        }
    }

    // Omit the decorative site menu import. All application handlers run from the shipped source.
    private fun client(name: String): String {
        val source = instrumentation.context.assets.open("$name-ui.js").bufferedReader().use { it.readText() }
        check("import '/site.js';" in source && "</script" !in source.lowercase())
        return "<script>" + source.replace("import '/site.js';", "") + "</script>"
    }

    private fun waitJs(open: Opened, condition: String) =
        compose.waitUntil(12_000) { js(open.web, "Boolean($condition)") == true }

    @Test fun realInboxClientsReadAndDeleteSyntheticMailAndSwitchPublicNumberFeeds() {
        prepare()
        val mailHtml = """
            <div id="mail-app" data-turnstile-sitekey="local-test"></div>
            <input id="mail-address"><div id="mail-bot-check"></div>
            <button id="mail-create">Create</button><button id="mail-refresh">Refresh</button>
            <button id="mail-copy">Copy</button><button id="mail-delete">Delete</button>
            <button id="mail-bot-retry">Retry</button><div id="mail-count"></div><div id="mail-empty"></div>
            <div id="mail-from"></div><div id="mail-expiry"></div><div id="mail-body"></div>
            <div id="mail-message-heading"></div><div id="mail-messages"></div><div id="mail-status"></div>
            <script>
              window.turnstile={render:(_,options)=>{setTimeout(()=>options.callback('local-fixture'),0);return 'local-widget';},remove(){}};
              const boxId='a'.repeat(32), boxToken='b'.repeat(64), createdAt=Date.now();
              const box={id:boxId,address:'v'+boxId+'@fixture.invalid',createdAt,expiresAt:createdAt+600000};
              window.requestLog=[];
              window.fetch=async(url,opts)=>{
                const {pathname,origin}=new URL(url,location.href), method=opts.method||'GET';
                if(origin!==location.origin)throw Error('Remote request');
                let body,status=200;
                if(pathname==='/api/mail/status')body={receivingEnabled:true,publicSignupEnabled:true};
                else if(pathname==='/api/mail/inbox' && method==='POST' && JSON.parse(opts.body).turnstileToken==='local-fixture'){
                    body={...box,token:boxToken};status=201;
                }else if(pathname==='/api/mail/inbox/'+boxId && opts.headers.Authorization==='Bearer '+boxToken){
                    if(method==='DELETE')status=204;
                    else body={...box,messages:[{id:'c'.repeat(32),from:'test@fixture.invalid',subject:'Local message',text:'Inbox acceptance body'}]};
                }else throw Error('Unknown local request');
                window.requestLog.push(method+' '+pathname);
                return new Response(status===204?null:JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
              };
            </script>
        """.trimIndent()
        val mail = open(HardenedTool.Mail, mailHtml + client("mail"))
        try {
            waitJs(mail, "!document.querySelector('#mail-create').disabled")
            js(mail.web, "document.querySelector('#mail-create').click()")
            waitJs(mail, "document.querySelector('#mail-address').value.endsWith('@fixture.invalid')")
            js(mail.web, "document.querySelector('#mail-refresh').click()")
            waitJs(mail, "document.querySelector('#mail-messages button')")
            js(mail.web, "document.querySelector('#mail-messages button').click()")
            assertEquals("Inbox acceptance body", js(mail.web, "document.querySelector('#mail-body').textContent"))
            js(mail.web, "document.querySelector('#mail-delete').click()")
            waitJs(mail, "document.querySelector('#mail-address').value==='No active inbox'")
            assertEquals(true, js(mail.web, "document.querySelector('#mail-messages').childElementCount===0 && requestLog.at(-1).startsWith('DELETE ')"))
        } finally { close(mail) }

        val smsHtml = """
            <div id="sms-app" data-api-path="/api/public-sms"></div>
            <select id="sms-provider"><option value="onlinesim">A</option><option value="gvpn">B</option></select>
            <select id="sms-country"></select><select id="sms-number"></select><input id="sms-address">
            <button id="sms-copy">Copy</button><button id="sms-refresh">Refresh</button>
            <div id="sms-empty"></div><div id="sms-coverage"></div><div id="sms-updated"></div>
            <div id="sms-inventory"></div><div id="sms-restrictions"></div><div id="sms-status"></div><div id="sms-messages"></div>
            <script>
              window.fetch=async(url)=>{
                const {origin,pathname}=new URL(url,location.href);
                if(origin!==location.origin || !['/api/public-sms','/api/public-sms-extra'].includes(pathname))throw Error('Unknown local request');
                const first=pathname==='/api/public-sms', provider=first?'OnlineSim':'GetVirtualPhoneNumber';
                const country=first?'44':'gb', national='7700900123';
                const payload={provider,checkedAt:Date.now(),restrictions:'Synthetic feed',omittedMessages:0,
                  countries:[{code:country,name:'United Kingdom',dialCode:'44'}],country,
                  numbers:[{national,e164:'+44'+national,lastActivity:''}],number:national,
                  messages:[{id:'synthetic',sender:'Fixture',text:'Sample from '+provider,receivedAt:''}]};
                return new Response(JSON.stringify(payload),{status:200,headers:{'Content-Type':'application/json'}});
              };
            </script>
        """.trimIndent()
        val sms = open(HardenedTool.Number, smsHtml + client("sms"))
        try {
            waitJs(sms, "document.querySelector('.sms-body')?.textContent==='Sample from OnlineSim'")
            js(sms.web, "const control=document.querySelector('#sms-provider');control.value='gvpn';control.dispatchEvent(new Event('change'))")
            waitJs(sms, "document.querySelector('.sms-body')?.textContent==='Sample from GetVirtualPhoneNumber'")
            assertEquals("+447700900123", js(sms.web, "document.querySelector('#sms-address').value"))
        } finally { close(sms) }
    }

    @Test fun approvedVirtualMicrophoneAndCameraAcquireAndReleaseRealTracksOnlyForPermittedTools() {
        prepare()
        for ((tool, kind) in listOf(HardenedTool.CipherScanner to "video", HardenedTool.Call to "audio",
            HardenedTool.Decoy to "audio", HardenedTool.Mail to "audio")) {
            val permitted = tool != HardenedTool.Mail
            val requests = AtomicReference<List<String>>(emptyList())
            val doc = """<button id="capture">Acquire test track</button><script>
                document.querySelector('#capture').onclick=async event=>{
                  const body=document.body;
                  if (!event.isTrusted || event.target!==event.currentTarget) {
                    body.dataset.result='Wrong capture gesture'; return;
                  }
                  body.dataset.phase='trusted click, requesting media';
                  try {
                    const s=await navigator.mediaDevices.getUserMedia({$kind:true});
                    body.dataset.phase='stream acquired';
                    const tracks=s.getTracks(); let observed;
                    try {
                      if (tracks.length!==1) throw Error('Unexpected track count '+tracks.length);
                      observed=tracks[0].kind+'-'+tracks[0].readyState;
                    } finally { tracks.forEach(track=>track.stop()); }
                    body.dataset.result=observed+'-'+tracks[0].readyState;
                  } catch(e) { body.dataset.result=e.name==='NotAllowedError'?e.name:String(e); }
                };
            </script>"""
            val open = open(tool, doc, media = { page, request ->
                assertTrue(page.activeDocument())
                requests.set(request.resources.toList())
                page.finishMedia(request, permitted)
            })
            try {
                tapControl(open, "#capture")
                val result = outcome(open) { "${tool.name}/$kind requested=${requests.get()}" }
                if (permitted) {
                    assertEquals(tool.name, "$kind-live-ended", result)
                    val expected = if (kind == "video") PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        else PermissionRequest.RESOURCE_AUDIO_CAPTURE
                    assertEquals(tool.name, listOf(expected), requests.get())
                    compose.runOnUiThread { assertTrue(open.page.mediaGranted) }
                } else {
                    assertEquals("NotAllowedError", result)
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
                    tapControl(open, "input[type=file]")
                    assertEquals(tool.name, "$mime:" + bytes.joinToString(",") { (it.toInt() and 255).toString() }, outcome(open))
                    assertEquals(tool.name, listOf(allowed), types.get())
                } finally { close(open) }
            } finally { resolver.delete(row, null, null) }
        }
    }
}
