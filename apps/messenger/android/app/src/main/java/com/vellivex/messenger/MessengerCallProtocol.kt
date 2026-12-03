package com.vellivex.messenger

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val callRandom = SecureRandom()
private val callEncoder = Base64.getUrlEncoder().withoutPadding()
private val callDecoder = Base64.getUrlDecoder()
private const val CALL_INVITE_KEY = "com.vellivex.call"
internal const val CALL_INVITE_LIFETIME = 90_000L
private const val MAX_CALL_SIGNAL = 70_000
private const val MAX_CALL_RESPONSE = 256 * 1024

data class MessengerCallInvite(
    val callId: String, val roomId: String, val caller: String, val callee: String,
    val video: Boolean, val expiresAt: Long, val secret: String,
) {
    override fun toString() = "MessengerCallInvite(redacted)"
}

internal fun newMessengerCallInvite(roomId: String, caller: String, callee: String, video: Boolean) =
    MessengerCallInvite(randomCallValue(16), roomId, caller, callee, video,
        System.currentTimeMillis() + CALL_INVITE_LIFETIME, randomCallValue(32))

private fun randomCallValue(size: Int): String {
    val value = ByteArray(size).also(callRandom::nextBytes)
    return try { callEncoder.encodeToString(value) } finally { value.fill(0) }
}

private fun String.isCallValue(size: Int): Boolean = length == (size * 8 + 5) / 6 &&
    all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' } &&
    runCatching { val raw = callDecoder.decode(this)
        try { raw.size == size && callEncoder.encodeToString(raw) == this } finally { raw.fill(0) }
    }.getOrDefault(false)

internal fun MessengerCallInvite.isCurrent(roomId: String, caller: String, callee: String,
    now: Long = System.currentTimeMillis()): Boolean =
    this.roomId == roomId && this.caller == caller && this.callee == callee && caller != callee &&
        roomId.startsWith("!") && roomId.length <= 255 && caller.startsWith("@") && caller.length <= 255 &&
        callee.startsWith("@") && callee.length <= 255 && expiresAt in (now + 1)..(now + CALL_INVITE_LIFETIME + 10_000) &&
        callId.isCallValue(16) && secret.isCallValue(32)

internal fun MessengerCallInvite.toCallContent(): String = JSONObject()
    .put("msgtype", "m.text").put("body", if (video) "Video call invitation" else "Voice call invitation")
    .put(CALL_INVITE_KEY, JSONObject().put("v", 1).put("id", callId).put("room", roomId)
        .put("from", caller).put("to", callee).put("video", video).put("expires_at", expiresAt)
        .put("secret", secret)).toString()

internal fun parseMessengerCallInvite(content: JSONObject): MessengerCallInvite? = runCatching {
    require(content.optString("msgtype") == "m.text" && !content.has("m.relates_to") && !content.has(GROUP_CALL_FIELD))
    val obj = content.getJSONObject(CALL_INVITE_KEY)
    require(obj.getInt("v") == 1 && obj.get("video") is Boolean && obj.get("expires_at") is Number)
    require(content.getString("body") == if (obj.getBoolean("video")) "Video call invitation" else "Voice call invitation")
    MessengerCallInvite(obj.getString("id"), obj.getString("room"), obj.getString("from"), obj.getString("to"),
        obj.getBoolean("video"), obj.getLong("expires_at"), obj.getString("secret"))
}.getOrNull()

/** Authenticate direction, sequence and participants along with each DTLS fingerprint in SDP. */
internal class MessengerCallCipher(private val invite: MessengerCallInvite, private val self: String) {
    private val key = callDecoder.decode(invite.secret)
    private val peer = if (self == invite.caller) invite.callee else invite.caller
    private var nextSent = 1
    private var nextReceived = 1

    init { require(key.size == 32 && self in listOf(invite.caller, invite.callee)) }

    private fun cipher(mode: Int, sender: String, seq: Int, nonce: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(JSONArray(listOf("com.vellivex.call.v1", invite.callId, invite.roomId,
                invite.caller, invite.callee, invite.video, sender, seq)).toString().encodeToByteArray())
        }

    fun seal(value: String): String {
        val plain = value.encodeToByteArray()
        try {
            require(plain.size in 1..MAX_CALL_SIGNAL && nextSent in 1..32)
            val nonce = ByteArray(12).also(callRandom::nextBytes)
            val sealed = cipher(Cipher.ENCRYPT_MODE, self, nextSent, nonce).doFinal(plain)
            nextSent++
            return callEncoder.encodeToString(nonce + sealed)
        } finally { plain.fill(0) }
    }

    fun open(value: String): String {
        require(value.length in 40..96_000 && nextReceived in 1..32)
        val encoded = callDecoder.decode(value)
        require(encoded.size in 29..(MAX_CALL_SIGNAL + 28))
        val plain = cipher(Cipher.DECRYPT_MODE, peer, nextReceived, encoded.copyOfRange(0,12))
            .doFinal(encoded, 12, encoded.size - 12)
        return try { nextReceived++; plain.decodeToString(throwOnInvalidSequence = true) }
        finally { plain.fill(0) }
    }

    fun close() = key.fill(0)
}

internal class MessengerCallRelay(context: Context, private val self: String, namespace: String = "default") {
    private val http = MessengerCallHttp(context,self,namespace,group=false)

    fun create(invite: MessengerCallInvite) {
        require(invite.caller == self)
        post("create", JSONObject().put("id", invite.callId).put("room", invite.roomId).put("peer", invite.callee))
    }
    fun send(id: String, data: String) { post("send", JSONObject().put("id", id).put("data", data)) }
    fun poll(id: String, after: Int): JSONObject = post("poll", JSONObject().put("id", id).put("after", after))
    fun end(id: String) { post("end", JSONObject().put("id", id)) }

    // Before an answer, the relay returns only the ended flag and leaves the device slot free.
    suspend fun awaitEndOfRing(id: String, expiresAt: Long, stillRinging: () -> Boolean) {
        while (stillRinging()) {
            val remaining = expiresAt - System.currentTimeMillis()
            if (remaining !in 1L..(CALL_INVITE_LIFETIME + 10_000L)) return
            delay(minOf(remaining, 4_000L))
            if (!stillRinging() || System.currentTimeMillis() >= expiresAt) return
            val ended = withContext(Dispatchers.IO) {
                try {
                    poll(id, 0).getBoolean("ended")
                } catch (error: CallHttpError) {
                    error.code in setOf(401, 403, 404)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // A network or keystore outage cannot confirm a hang-up. The local timer still expires.
                    false
                }
            }
            if (ended) return
        }
    }

    private fun post(route:String,body:JSONObject) = http.post(route,body)
}

private class CallHttpError(val code: Int) : IOException("Call service unavailable.")

internal class MessengerCallHttp(context:Context, private val self:String, namespace:String, private val group:Boolean) {
    private val store = MessengerSessionStore(context.applicationContext, namespace)
    private val auth = MessengerEmailAuth(context.applicationContext)

    fun deviceId():String {
        val saved=store.read() ?: throw IOException("Sign in to make a call.")
        saved.storeKey.fill(0)
        require(saved.session.userId==self)
        return saved.session.deviceId
    }
    fun post(route: String, body: JSONObject): JSONObject {
        val saved = store.read() ?: throw IOException("Sign in to make a call.")
        saved.storeKey.fill(0)
        require(saved.session.userId == self)
        val base = auth.checkedBaseUrl(saved.session.homeserverUrl)
        val service = if (group) "group-call/v1" else "call"
        require(route in setOf("capabilities","create","accept","lease","send","poll","end"))
        val connection = URI("$base/_synapse/client/vellivex/$service/$route").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = if (group) 3500 else 6500
            connection.readTimeout = if (group) 3500 else 8500
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer ${saved.session.accessToken}")
            connection.setRequestProperty("Content-Type","application/json")
            connection.setRequestProperty("Accept","application/json")
            val data = body.toString().encodeToByteArray()
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
            val status = connection.responseCode
            if (status != 200) throw CallHttpError(status)
            val result = java.io.ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val block = ByteArray(4096)
                while (true) {
                    val count = stream.read(block)
                    if (count < 0) break
                    if (result.size() + count > MAX_CALL_RESPONSE) throw IOException("Invalid call response.")
                    result.write(block, 0, count)
                }
            }
            return JSONObject(result.toString("UTF-8"))
        } finally { connection.disconnect() }
    }
}
