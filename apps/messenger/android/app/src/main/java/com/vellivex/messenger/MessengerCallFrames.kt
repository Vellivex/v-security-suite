package com.vellivex.messenger

import android.content.res.AssetManager
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

internal const val CALL_FRAME_FAILURE =
    "Couldn’t protect the call. Update Vellivex Messenger and Android System WebView on each phone, then try again."

// Element Call 0.28.2 embeds the LiveKit E2EE worker as a single JS string.
// Reuse that exact implementation. Only this pinned literal can be served to
// the local call page. A widget update needs a fresh interoperability test.
internal const val CALL_FRAME_BUNDLE = "element-call/assets/index-CqnG6OLe.js"
internal fun callFrameWorkerSource(bundle: InputStream): ByteArray {
    var skip = 1_322_242L
    while (skip > 0) {
        val count = bundle.skip(skip)
        if (count > 0) skip -= count
        else { check(bundle.read() >= 0); skip-- }
    }
    val literal = ByteArray(98_531)
    var offset = 0
    while (offset < literal.size) {
        val read = bundle.read(literal, offset, literal.size - offset)
        check(read > 0)
        offset += read
    }
    val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(literal))
    check(digest == "+WxL0mHougSa/OJb6SbMh3sc5KrSbu3yczZ8/OXudDk=")
    return "window.VellivexFrameSource='".encodeToByteArray() + literal + "';".encodeToByteArray()
}

// Load the worker as a bundled script and create a local Blob worker, as in
// Element Call. Dedicated workers never need network access or a bearer.
internal fun callFrameAsset(assets: AssetManager, url: String): WebResourceResponse? {
    val input = when (url) {
        "https://appassets.androidplatform.net/camera-mask.js" -> assets.open("messenger-call/camera-mask.js")
        "https://appassets.androidplatform.net/voice-worklet-source.js" -> assets.open("messenger-call/voice-worklet-source.js")
        "https://appassets.androidplatform.net/voice-chain.js" -> assets.open("messenger-call/voice-chain.js")
        "https://appassets.androidplatform.net/media.js" -> assets.open("messenger-call/media.js")
        "https://appassets.androidplatform.net/media-library.js" -> try {
            ByteArrayInputStream(assets.open(CALL_FRAME_BUNDLE).use(::callFrameWorkerSource))
        } catch (_: Exception) {
            return WebResourceResponse("text/plain", "utf-8", 404, "Not found",
                emptyMap(), ByteArrayInputStream(byteArrayOf()))
        }
        else -> return null
    }
    return WebResourceResponse("application/javascript", "utf-8", 200, "OK",
        mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"), input)
}
