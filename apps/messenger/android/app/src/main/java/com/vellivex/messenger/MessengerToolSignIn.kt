package com.vellivex.messenger

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

private const val BROKER = "https://call.vellivex.com"
private val token = Regex("[A-Za-z0-9_-]{43}")

internal class MessengerToolFlow(val id: String, val browser: String, val tool: HardenedTool)

internal fun nativeToolFlowId(url: String): String? {
    val uri = Uri.parse(url)
    if (uri.scheme != "https" || uri.encodedAuthority != "call.vellivex.com" || uri.encodedPath != "/access" ||
        uri.queryParameterNames != setOf("flow")) return null
    return uri.getQueryParameters("flow").singleOrNull()?.takeIf(token::matches)
}

internal fun profileToolFlow(web: WebView, tool: HardenedTool): MessengerToolFlow? {
    val id = nativeToolFlowId(web.url.orEmpty()) ?: return null
    val cookies = WebViewCompat.getProfile(web).cookieManager.getCookie(BROKER) ?: return null
    // Send only the digest of the broker's short-lived flow challenge. Session cookies stay in this profile.
    val challenge = cookies.split(';').map(String::trim).filter { it.startsWith("__Host-vellivex_apps_browser=") }
        .singleOrNull()?.substringAfter('=')?.takeIf(token::matches) ?: return null
    val digest = MessageDigest.getInstance("SHA-256").digest(challenge.toByteArray(Charsets.US_ASCII))
    return MessengerToolFlow(id, Base64.getUrlEncoder().withoutPadding().encodeToString(digest), tool)
}

internal fun authorizeMessengerTool(proof: String) {
    require(proof.length in 1..2400 && proof.startsWith("VXTOOLS1."))
    val connection = URL("$BROKER/api/app-access/messenger-authorize").openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
        connection.connectTimeout = 8000
        connection.readTimeout = 10000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("X-Vellivex-Client", "android-messenger")
        val body = JSONObject().put("proof", proof).toString().toByteArray(Charsets.US_ASCII)
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
        check(connection.responseCode == 200 && connection.contentType?.substringBefore(';') == "application/json")
        connection.inputStream.use { stream ->
            val reply = ByteArray(257)
            var used = 0
            while (used < reply.size) {
                val read = stream.read(reply, used, reply.size - used)
                if (read < 0) break
                used += read
            }
            check(used in 1..256 && JSONObject(reply.decodeToString(endIndex = used)).optBoolean("authorized"))
        }
    } finally { connection.disconnect() }
}
