package com.vellivex.messenger

import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Session

internal data class SafetyDevice(val id: String, val name: String, val current: Boolean, val lastSeen: Long?)

internal enum class SafetyReport(val label: String) {
    Spam("Spam"), Fraud("Scam or impersonation"), Abuse("Harassment"), Other("Other abuse")
}

/** Only the authenticated session's own homeserver may receive a credential. */
internal class MessengerSafetyHttp(auth: MessengerEmailAuth, private val session: Session) {
    private val base = auth.checkedBaseUrl(session.homeserverUrl)
    private val matrix = "/_matrix/client/v3"
    private val devices = "/_synapse/client/vellivex/devices"

    fun list(): List<SafetyDevice> {
        val values = request("$matrix/devices", "GET").getJSONArray("devices")
        return (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            val id = value.getString("device_id")
            require(validDevice(id))
            val name = (value.opt("display_name") as? String).orEmpty()
                .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.take(60)
            SafetyDevice(id, name, id == session.deviceId, value.optLong("last_seen_ts").takeIf { it > 0 })
        }.sortedByDescending { it.current }
    }

    fun requestRemoval(target: String, email: String): String {
        check(validDevice(target) && target != session.deviceId && isValidMessengerEmail(email))
        return request("$devices/request", "POST", JSONObject().put("device_id", target).put("email", email))
            .getString("challenge_id").also { require(it.length in 1..128) }
    }

    fun revoke(target: String, challenge: String, code: String) {
        require(validDevice(target) && target != session.deviceId && Regex("[0-9]{8}").matches(code))
        val body = JSONObject().put("device_id", target).put("challenge_id", challenge).put("code", code)
        check(request("$devices/confirm", "POST", body).getString("removed") == target)
    }

    private fun validDevice(id: String) = id.length in 1..256 && id.all { it.code in 33..126 }

    private fun request(path: String, method: String, body: JSONObject? = null): JSONObject {
        val http = URI(base + path).toURL().openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.requestMethod = method
            http.connectTimeout = 8_000
            http.readTimeout = 15_000
            http.setRequestProperty("Accept", "application/json")
            http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            if (body != null) {
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().encodeToByteArray()
                try {
                    http.setFixedLengthStreamingMode(bytes.size)
                    http.outputStream.use { it.write(bytes) }
                } finally { bytes.fill(0) }
            }
            when (http.responseCode) {
                200 -> Unit
                429 -> throw MessengerFailure("Too many attempts. Please try again later.")
                404 -> if (path.startsWith(devices)) throw MessengerFailure("Update the messaging server to use remote sign-out.")
                    else throw MessengerFailure("The selected item is unavailable.")
                else -> throw MessengerFailure("The server could not confirm the request. Refresh before trying again.")
            }
            return http.inputStream.use { input ->
                val buffer = ByteArray(128 * 1024 + 1)
                try {
                    var size = 0
                    while (size < buffer.size) {
                        val count = input.read(buffer, size, buffer.size - size)
                        if (count < 0) break
                        size += count
                    }
                    require(size in 1 until buffer.size)
                    JSONObject(buffer.decodeToString(endIndex = size))
                } finally { buffer.fill(0) }
            }
        } finally { http.disconnect() }
    }
}
