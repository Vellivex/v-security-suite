package com.vellivex.messenger

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val callRandom = SecureRandom()
private val callEncoder = Base64.getUrlEncoder().withoutPadding()
private val callDecoder = Base64.getUrlDecoder()
internal const val CALL_INVITE_KEY = "com.vellivex.call"
internal val CALL_INVITE_BODIES = setOf("Voice call invitation", "Video call invitation")
internal const val CALL_INVITE_LIFETIME = 90_000L
private const val MAX_CALL_SIGNAL = 70_000
private const val MAX_CALL_RESPONSE = 256 * 1024

/** An unanswered call must expire on time even after sleep or a backwards clock correction. */
internal class MessengerAnswerWindow(
    private val expiresAt: Long,
    wallNow: Long,
    private val elapsedStart: Long,
) {
    val duration = (expiresAt - wallNow).coerceIn(0L, CALL_INVITE_LIFETIME + 10_000L)

    fun isOpen(wallNow: Long, elapsedNow: Long): Boolean =
        wallNow < expiresAt && elapsedNow - elapsedStart in 0L until duration
}

internal const val CALL_SETUP_MS = 40_000L
internal const val CALL_RECONNECT_MS = 25_000L
internal const val CALL_AUDIO_CHECK_MS = 4_000L

private fun temporaryCallFailure(error: IOException): Boolean = when (error) {
    is MessengerCallRelay.RelayError -> error.status in setOf(502, 503, 504)
    is SocketException, is SocketTimeoutException, is UnknownHostException, is EOFException -> true
    else -> false
}

// Only for read-only discovery and current attendance. The second read must
// revalidate the current session. Never retry a rejection or syntactically bad reply.
internal suspend fun <T> readCallRoute(
    mayRetry: () -> Boolean = { true },
    read: suspend () -> T,
): T {
    currentCoroutineContext().ensureActive()
    val result = try {
        read()
    } catch (error: IOException) {
        if (!temporaryCallFailure(error) || !mayRetry()) throw error
        delay(300L)
        if (!mayRetry()) throw error
        currentCoroutineContext().ensureActive()
        read()
    }
    currentCoroutineContext().ensureActive()
    return result
}

// A lost response can follow a successful delivery. The direct call service
// deduplicates the identical sealed value, even when its signal queue is full.
// Never seal it again or retry an invitation, room change or rejected request.
internal suspend fun sendSealedCallSignal(value: String, active: () -> Boolean,
    verify: suspend () -> Unit, send: suspend (String) -> Unit) {
    check(active())
    try {
        send(value)
    } catch (error: IOException) {
        if (!temporaryCallFailure(error) || !active()) throw error
        verify()
        if (!active()) throw error
        send(value)
    }
}

/** Remember only the current Android network handle for the lifetime of the call.
 * The first callback is a baseline. Android may replace it without delivering onLost.
 */
internal class CallNetworkChanges<T : Any> {
    private var current: T? = null
    private var lost = false

    fun available(network: T): Boolean {
        val changed = lost || (current != null && current != network)
        current = network
        lost = false
        return changed
    }

    fun lost(network: T): Boolean {
        if (current != network || lost) return false
        current = null
        lost = true
        return true
    }
}

/** Elapsed times only. The ringing deadline belongs to the invitation, not to a media interruption. */
internal class MessengerCallContinuity {
    var established = false
        private set
    private var answeredAt: Long? = null
    private var interruptedAt: Long? = null
    private var handoffAt: Long? = null
    private var failedReads = 0

    // The renderer's own timer only starts after capture succeeds. Bound the
    // wait for the first offer, permission callback and first audio as well.
    fun accepted(now: Long) {
        if (!established && answeredAt == null) answeredAt = now
    }

    fun mediaChanged(connected: Boolean, now: Long) {
        if (connected) {
            established = true
            interruptedAt = null
        } else if (established && interruptedAt == null) {
            interruptedAt = now
        }
    }

    // A network change can precede WebRTC's first interruption callback. Give
    // transient reads extra time but never prolong an existing media deadline.
    fun networkChanged(now: Long) {
        if ((established || answeredAt != null) && handoffAt == null) handoffAt = now
    }

    fun mediaTimeLeft(now: Long): Long? {
        val since = (if (established) interruptedAt else answeredAt) ?: return null
        val limit = if (established) CALL_RECONNECT_MS else CALL_SETUP_MS
        return (limit - (now - since)).coerceIn(0L, limit)
    }

    // A display waking up or a network handoff can put sync briefly behind
    // the media connection. Never extend either media timer to wait for it.
    fun syncWaitMs(now: Long): Long {
        val left = mediaTimeLeft(now) ?: return 6_000L
        return if (established) left else minOf(left, 6_000L)
    }

    fun timedOut(started: Long, answered: Boolean, now: Long): Boolean {
        if (!established && answered && now - started >= CALL_INVITE_LIFETIME + CALL_SETUP_MS) return true
        // Mirror the WebRTC watchdog even if its WebView timer is suspended in the background.
        return mediaTimeLeft(now) == 0L
    }

    // A poll can safely reuse its cursor. A successful read replenishes
    // this budget independently of the single duplicate allowed for a send.
    fun retryPollAfter(error: IOException, now: Long? = null): Long? {
        // Setup polls use the same authenticated cursor as an established call.
        // Neither a successful retry nor an ICE state change renews the invitation.
        if (!temporaryCallFailure(error)) return null
        val first = listOfNotNull(interruptedAt, handoffAt).minOrNull()
        val left = if (now != null && first != null) {
            val changeLeft = CALL_RECONNECT_MS - (now - first)
            minOf(changeLeft, mediaTimeLeft(now) ?: changeLeft)
        } else null
        if (left != null && left !in 1..CALL_RECONNECT_MS) return null
        val pause = when (failedReads) {
            0 -> if (established) 750L else 400L
            1 -> if (established) 1_500L else 1_000L
            in 2..10 -> when {
                established && left != null -> 2_500L
                // A change after accepting can leave the first Wi-Fi poll
                // stranded while the mobile network gets a usable route.
                answeredAt != null && left != null && failedReads < 4 -> 1_500L
                else -> return null
            }
            else -> return null
        }
        if (left != null && pause >= left) return null
        failedReads++
        return pause
    }

    fun pollSucceeded() { failedReads = 0; handoffAt = null }
}

data class MessengerCallInvite(
    val callId: String, val roomId: String, val caller: String, val callee: String,
    val video: Boolean, val expiresAt: Long, val secret: String,
    val callerMedia: String, val calleeMedia: String,
) {
    override fun toString() = "MessengerCallInvite(redacted)"
    internal fun mediaKeys(outgoing: Boolean): JSONArray {
        require(validMedia())
        return if (outgoing) JSONArray().put(callerMedia).put(calleeMedia)
        else JSONArray().put(calleeMedia).put(callerMedia)
    }
    internal fun validMedia() = callerMedia.isCallValue(32) && calleeMedia.isCallValue(32) &&
        callerMedia != calleeMedia && callerMedia != secret && calleeMedia != secret
}

internal fun newMessengerCallInvite(roomId: String, caller: String, callee: String, video: Boolean) =
    MessengerCallInvite(randomCallValue(16), roomId, caller, callee, video,
        System.currentTimeMillis() + CALL_INVITE_LIFETIME, randomCallValue(32), newCallMediaKey(), newCallMediaKey())

internal fun newCallMediaKey() = randomCallValue(32)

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
        callId.isCallValue(16) && secret.isCallValue(32) && validMedia()

internal fun MessengerCallInvite.toCallContent(): String = JSONObject()
    .put("msgtype", "m.text").put("body", if (video) "Video call invitation" else "Voice call invitation")
    .put(CALL_INVITE_KEY, JSONObject().put("v", 2).put("id", callId).put("room", roomId)
        .put("from", caller).put("to", callee).put("video", video).put("expires_at", expiresAt)
        .put("secret", secret).put("media", mediaKeys(true))).toString()

internal fun parseMessengerCallInvite(content: JSONObject): MessengerCallInvite? = runCatching {
    val obj = content.getJSONObject(CALL_INVITE_KEY)
    require(content.optString("msgtype") == "m.text" && !content.has("m.relates_to"))
    require(obj.opt("v") == 2 && obj.get("video") is Boolean)
    val media = obj.getJSONArray("media")
    require(media.length() == 2)
    require(content.optString("body") == if (obj.getBoolean("video")) "Video call invitation" else "Voice call invitation")
    MessengerCallInvite(obj.getString("id"), obj.getString("room"), obj.getString("from"), obj.getString("to"),
        obj.getBoolean("video"), obj.getLong("expires_at"), obj.getString("secret"),
        media.get(0) as String, media.get(1) as String).also { require(it.validMedia()) }
}.getOrNull()

// Expire the protected cache entry at the original ringing deadline. An
// already joined call holds its own in-memory keys until teardown.
internal fun callMediaExpiry(content: JSONObject, now: Long): Long {
    require(content.has(CALL_INVITE_KEY) != content.has(GROUP_CALL_FIELD))
    val expiry = if (content.has(CALL_INVITE_KEY)) {
        requireNotNull(parseMessengerCallInvite(content)).expiresAt
    } else {
        val event = content.getJSONObject(GROUP_CALL_FIELD)
        require(event.opt("v") == 2)
        val payload = event.getJSONObject("payload")
        when (event.opt("type")) {
            "invite" -> payload.getLong("expires")
            "accept" -> MessengerGroupCall.fromContext(payload.getJSONArray("context")).expiresAt
            else -> error("Invalid call event")
        }
    }
    require(now > 0 && expiry > now && expiry - now <= CALL_INVITE_LIFETIME + 10_000L)
    return expiry
}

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
    private val http = MessengerCallHttp(context, self, namespace, group = false)

    fun create(invite: MessengerCallInvite) {
        require(invite.caller == self)
        post("create", JSONObject().put("id", invite.callId).put("room", invite.roomId).put("peer", invite.callee))
    }
    fun send(id: String, data: String) { post("send", JSONObject().put("id", id).put("data", data)) }
    // A callee may check for caller hang-up without claiming the call or receiving its media offer.
    fun isRinging(id: String): Boolean = try {
        !post("poll", JSONObject().put("id", id).put("after", 0)).getBoolean("ended")
    } catch (error: RelayError) {
        if (error.status in setOf(401, 403, 404)) false else throw error
    }

    private var legacyCallId: String? = null

    suspend fun poll(id: String, after: Int): JSONObject {
        val started = System.nanoTime()
        while (true) {
            // An older relay fails while waiting with an empty cursor. Once identified,
            // ask it to repeat the last immutable signal so the read returns immediately.
            val replay = after > 0 && legacyCallId == id
            val cursor = if (replay) after - 1 else after
            val response = try {
                readCursor(id, cursor)
            } catch (error: RelayError) {
                if (error.status != 500 || replay) throw error
                legacyCallId = id
                if (after == 0) {
                    // No previous signal exists yet. Wait for a real answer/offer or stop
                    // at the ringing deadline. An HTTP failure never accepts the call.
                    if ((System.nanoTime() - started) / 1_000_000L >= CALL_INVITE_LIFETIME) throw error
                    delay(700)
                }
                continue
            }
            if (replay && !response.getBoolean("ended")) {
                val events = response.getJSONArray("events")
                if (events.length() !in 1..2 || events.getJSONObject(0).getInt("seq") != after)
                    throw IOException("The call signal sequence changed.")
                events.remove(0)
            }
            return response
        }
    }

    private suspend fun readCursor(id: String, cursor: Int): JSONObject {
        val body = JSONObject().put("id", id).put("after", cursor)
        return try { post("poll", body) } catch (error: RelayError) {
            // A final ringing check may briefly occupy this device's long poll as it answers.
            if (error.status != 429) throw error
            delay(2_200)
            post("poll", body)
        }
    }
    fun end(id: String) { post("end", JSONObject().put("id", id)) }
    suspend fun mediaRelay(): JSONObject? = http.mediaRelay()

    internal class RelayError(val status: Int) : IOException("Call service unavailable (HTTP $status).")

    private fun post(route: String, body: JSONObject): JSONObject = http.post(route, body)
}

internal class MessengerCallHttp(context: Context, private val self: String, namespace: String, private val group: Boolean) {
    private val store = MessengerSessionStore(context.applicationContext, namespace)
    private val auth = MessengerEmailAuth(context.applicationContext)
    private val service = if (group) "group-call/v1" else "call"
    private val allowedRoutes = if (group) setOf("capabilities", "create", "accept", "lease", "send", "poll", "end")
        else setOf("create", "send", "poll", "end")

    suspend fun mediaRelay(): JSONObject? = try {
        readCallRoute {
            val saved = store.read()
            saved?.storeKey?.fill(0)
            if (saved?.session?.userId == self) auth.mediaRelay(saved.session) else null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Direct candidates still work when the optional relay is absent or unavailable.
        null
    }

    fun deviceId(): String {
        val saved = store.read() ?: throw IOException("Sign in to make a call.")
        saved.storeKey.fill(0)
        require(saved.session.userId == self)
        return saved.session.deviceId
    }

    fun post(route: String, body: JSONObject): JSONObject {
        require(route in allowedRoutes)
        return request("$service/$route", body)
    }

    fun groupOptions(): CallServices {
        check(group)
        val saved = store.read() ?: return CallServices.Unreachable
        saved.storeKey.fill(0)
        if (saved.session.userId != self) return CallServices.Unreachable
        val origin = auth.checkedBaseUrl(saved.session.homeserverUrl)
        return CallServices.advertised(post("capabilities", JSONObject()), origin)
    }

    fun enableConference(roomId: String, expectedPowerEvent: String): JSONObject {
        check(BuildConfig.DEBUG && group)
        return request("conference/v1/enable", JSONObject().put("room", roomId).put("expectedPowerEvent", expectedPowerEvent))
    }

    fun conferenceDevices(roomId: String): JSONObject {
        check(group)
        return request("conference/v1/devices", JSONObject().put("room", roomId))
    }

    fun privateConferenceTicket(invite: PrivateCallInvite, service: ConferenceService): JSONObject {
        check(group && service.permitsPrivateCalls())
        val local = ConferenceDevice(self,deviceId())
        val reply = request("rtc/livekit/get_token", privateTicketRequest(invite,service,local),service.homeserver)
        // Do not forward a service-selected URL, device, debug text or any
        // other untrusted fields into the embedded conference widget.
        val token = reply.opt("jwt") as? String ?: throw ConferenceAdmissionDenied()
        if (token.length !in 16..16384 || !token.all { it.isLetterOrDigit() || it in "-_." })
            throw ConferenceAdmissionDenied()
        return JSONObject().put("jwt",token)
    }

    private fun request(path: String, body: JSONObject, matrixRtcOrigin: String? = null): JSONObject {
        val saved = store.read() ?: throw IOException("Sign in to make a call.")
        saved.storeKey.fill(0)
        require(saved.session.userId == self)
        val base = auth.checkedBaseUrl(saved.session.homeserverUrl)
        if (path == "conference/v1/enable") check(BuildConfig.DEBUG && base == CONFERENCE_FIXTURE_ORIGIN)
        val url = if (matrixRtcOrigin == null) "$base/_synapse/client/vellivex/$path" else {
            check(group && base == matrixRtcOrigin && path == "rtc/livekit/get_token")
            "$base/_matrix/client/v1/rtc/livekit/get_token"
        }
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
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
            if (status != 200) throw MessengerCallRelay.RelayError(status)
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
