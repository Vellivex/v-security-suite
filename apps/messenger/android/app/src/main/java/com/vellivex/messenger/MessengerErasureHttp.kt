package com.vellivex.messenger

import android.content.Context
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONObject

internal class ErasureHttpFailure(val status: Int) : Exception()
internal class MessengerErasureHttp(context: Context) {
    private val auth = MessengerEmailAuth(context)

    fun post(origin: String, route: String, body: JSONObject, bearer: String? = null): JSONObject {
        val base = auth.checkedBaseUrl(origin)
        val conn = URI("$base/_synapse/client/vellivex/erasure/$route").toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
            val bytes = body.toString().encodeToByteArray()
            try { conn.outputStream.use { it.write(bytes) } } finally { bytes.fill(0) }
            val status = conn.responseCode
            val replacement = route == "replace-v1/confirm" || route == "replace-v1/status"
            if (status != 200 && !((route == "execute" || replacement) && status == 202)) throw ErasureHttpFailure(status)
            val response = conn.inputStream.use { input ->
                val buf = ByteArray(4097)
                var length = 0
                while (length < buf.size) {
                    val n = input.read(buf, length, buf.size-length)
                    if (n < 0) break
                    length += n
                }
                check(length in 1..4096)
                JSONObject(buf.decodeToString(endIndex = length))
            }
            if (replacement) check(response.opt("profile_replacement") == 1)
            if (route == "execute" || replacement) {
                check(status == 200 && response.getString("state") == "complete" ||
                    status == 202 && response.getString("state") == "pending")
            }
            return response
        } finally { conn.disconnect() }
    }
}
