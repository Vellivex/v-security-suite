package com.vellivex.messenger

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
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

    fun checkContactCode(peer: String): MessengerContactCode {
        require(peer != session.userId && matrixUserId(peer) == peer &&
            peer.substringAfter(':') == session.userId.substringAfter(':'))
        val query = JSONObject().put("device_keys", JSONObject()
            .put(session.userId, org.json.JSONArray()).put(peer, org.json.JSONArray()))
        return directoryContactCode(session.userId, peer, request("$matrix/keys/query", "POST", query))
    }

    // A second device, changed key, stale lookup or inconsistent response
    // suspends the pair. A server response alone never enrolls a phone.
    fun protectedPair(peer: String, room: String, current: MessengerContactCode): ProtectedPair {
        require(peer != session.userId && matrixUserId(peer)==peer &&
            peer.substringAfter(':') == session.userId.substringAfter(':'))
        val query = JSONObject().put("device_keys",JSONObject()
            .put(session.userId,org.json.JSONArray()).put(peer,org.json.JSONArray()))
        val response = request("$matrix/keys/query","POST",query)
        require(directoryContactCode(session.userId,peer,response).qr == current.qr)
        return checkedProtectedPair(session.userId,session.deviceId,peer,room,current.digits,response)
    }

    // Validate one small directory batch at a time. Every pair is checked against
    // the same locally held account, even if the homeserver supplies extra keys.
    fun protectedPairs(room: String, codes: Map<String, MessengerContactCode>): Map<String, ProtectedPair> {
        require(codes.size in 1..99)
        val owner = session.userId
        val pairs = linkedMapOf<String, ProtectedPair>()
        for (peers in codes.keys.chunked(12)) {
            val users = listOf(owner) + peers
            val keys = JSONObject()
            for (user in users) {
                require(matrixUserId(user) == user && user.substringAfter(':') == owner.substringAfter(':'))
                keys.put(user, org.json.JSONArray())
            }
            val all = request("$matrix/keys/query", "POST", JSONObject().put("device_keys", keys))
            require(!all.has("failures") || all.getJSONObject("failures").length() == 0)
            val fields = listOf("master_keys", "device_keys", "self_signing_keys")
            for (field in fields) require(all.getJSONObject(field).keys().asSequence().toSet() == users.toSet())
            for (user in users) requireAutomaticDeviceSignatures(user,all)
            for (peer in peers) {
                val both = JSONObject()
                for (field in fields) {
                    val source = all.getJSONObject(field)
                    both.put(field, JSONObject().put(owner, source.getJSONObject(owner)).put(peer, source.getJSONObject(peer)))
                }
                val code = codes.getValue(peer)
                require(directoryContactCode(owner, peer, both).qr == code.qr)
                pairs[peer] = checkedProtectedPair(owner, session.deviceId, peer, room, code.digits, both)
            }
        }
        return pairs
    }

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

    fun blocks(): MatrixBlockLists {
        val user = URLEncoder.encode(session.userId, "UTF-8").replace("+", "%20")
        fun path(list: BlockList) = "$matrix/user/$user/account_data/${list.event}"
        return MatrixBlockLists(
            get = { list ->
                try { request(path(list), "GET", accountData = true) }
                catch (_: MissingAccountEvent) { null }
            },
            put = { list, body -> request(path(list), "PUT", body, accountData = true) },
        )
    }

    // Sliding sync can omit custom state on a fresh install. Ask for the full event so
    // that a state write by someone other than the creator cannot select an older notice.
    fun sharedTimerEvent(room: String): JSONObject? {
        val id = URLEncoder.encode(room, "UTF-8").replace("+", "%20")
        return try { request("$matrix/rooms/$id/state/$SHARED_TIMER_STATE?format=event", "GET", accountData = true) }
        catch (_: MissingAccountEvent) { null }
    }

    fun previousTimerEvent(room: String, stateId: String): JSONObject {
        require(validPollEventId(stateId))
        fun segment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        return try { request("$matrix/rooms/${segment(room)}/event/${segment(stateId)}", "GET", accountData = true) }
        catch (_: MissingAccountEvent) { throw TimerHistoryUnavailable() }
    }

    private class MissingAccountEvent : Exception()

    private fun validDevice(id: String) = id.length in 1..256 && id.all { it.code in 33..126 }

    private fun request(path: String, method: String, body: JSONObject? = null, accountData: Boolean = false): JSONObject {
        val http = URI(base + path).toURL().openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
            http.requestMethod = method
            http.connectTimeout = if (accountData) 3_000 else 8_000
            http.readTimeout = if (accountData) 4_000 else 15_000
            http.setRequestProperty("Accept", "application/json")
            http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            if (body != null) {
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().encodeToByteArray()
                try {
                    if (accountData) require(bytes.size <= 128 * 1024)
                    http.setFixedLengthStreamingMode(bytes.size)
                    http.outputStream.use { it.write(bytes) }
                } finally { bytes.fill(0) }
            }
            when (http.responseCode) {
                200 -> Unit
                403 -> {
                    if (accountData && method == "GET" && path.startsWith("$matrix/rooms/") && "/event/" in path &&
                        http.errorStream?.use { readJson(it) }?.optString("errcode") == "M_FORBIDDEN")
                        throw TimerHistoryUnavailable()
                    throw MessengerFailure("The server could not confirm the request. Refresh before trying again.")
                }
                429 -> throw MessengerFailure("Too many attempts. Please try again later.")
                404 -> {
                    if (accountData && method == "GET" && http.errorStream?.use { readJson(it) }?.optString("errcode") == "M_NOT_FOUND")
                        throw MissingAccountEvent()
                    if (path.startsWith(devices)) throw MessengerFailure("Update the messaging server to use remote sign-out.")
                    throw MessengerFailure("The selected item is unavailable.")
                }
                else -> throw MessengerFailure("The server could not confirm the request. Refresh before trying again.")
            }
            return http.inputStream.use { readJson(it) }
        } finally { http.disconnect() }
    }

    private fun readJson(input: InputStream): JSONObject {
        val buffer = ByteArray(128 * 1024 + 1)
        return try {
            var size = 0
            while (size < buffer.size) {
                val count = input.read(buffer, size, buffer.size - size)
                if (count < 0) break
                size += count
            }
            require(size in 1 until buffer.size)
            JSONObject(buffer.decodeToString(endIndex = size, throwOnInvalidSequence = true))
        } finally { buffer.fill(0) }
    }
}
