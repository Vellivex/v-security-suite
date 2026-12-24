// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.CookieHandler
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

internal const val SEALED_ORIGIN = "https://messenger.vellivex.com"
internal const val DIRECTORY_PIN = "messenger.vellivex.com/keys/v1+e6fa9c8a+Ac2JjldT3S2fs1vMyinW7fAj/XhL9MYYtclTJ81v1af+"
internal enum class PrivateAction { Inspect, Publish, Withdraw, Invite, Check, Send, Retry, Discard, CloseBox }
internal class PrivateText(val own: Boolean, val text: String, val until: Long,
    val coveredId: String? = null, val verifiedLog: TransparencySnapshot? = null, val checkedAt: Long = 0L,
    val waitingForRead: Boolean = false) {
    init {
        require((coveredId == null) == (verifiedLog == null))
        if (waitingForRead) require(coveredId != null)
        if (coveredId != null) require(!own && text.isEmpty() && validPollEventId(coveredId) &&
            checkedAt > 0 && until > checkedAt && (waitingForRead || until < Long.MAX_VALUE))
    }
    override fun toString() = "PrivateText(hidden)"

    companion object {
        // A covered row carries a reference to the already verified public log,
        // never the message or a closure holding its plaintext.
        fun reviewed(row: MessengerMessage, current: TransparencySnapshot, at: Long): PrivateText {
            val deadline = row.expiresAt ?: Long.MAX_VALUE
            require(deadline > at)
            if (!row.bodyCovered) return PrivateText(row.own, row.text, deadline)
            require(if (row.waitingForRead) row.openWindowMillis == 0L else row.openWindowMillis in OPEN_TEXT_WINDOWS)
            return PrivateText(row.own, "", deadline, row.id, current, at, row.waitingForRead)
        }
    }
}
internal class SealedReveal(val line: PrivateText? = null, val viewer: OpenedLocalText? = null) {
    init { require((line == null) != (viewer == null)) }
    override fun toString() = "SealedReveal(hidden)"
}

// The repository supplies a freshly authenticated row and durable callbacks.
// The two timer policies are exclusive. Neither can fall back to normal display.
internal fun MessengerSafetyPolicy.consumeSealedText(owner: String, room: MessengerRoom, expected: PrivateText,
    actual: MessengerMessage, at: Long, elapsed: Long, save: (MessengerSafetyPolicy) -> Unit,
    forget: () -> Unit): SealedReveal? {
    val log = checkNotNull(expected.verifiedLog)
    check(!actual.own && actual.sender == room.peerId && actual.id == expected.coveredId &&
        actual.delivery == MessengerDelivery.Received && actual.text.isNotBlank() &&
        expected.checkedAt <= at && at < expected.until && allows(room.id,actual.sender,actual.id,actual.timestampMillis))
    val row = messageDeadline(room,actual.copy(expiresAt = minOf(expected.until,actual.expiresAt ?: Long.MAX_VALUE)),at)
    check((row.expiresAt ?: 0L) > at)
    if (expected.waitingForRead) {
        check(row.openWindowMillis == 0L)
        val timers = incomingTimers.startReading(room,listOf(row),at)
        val next = if (timers === incomingTimers) this else copy(incomingTimers = timers)
        val reviewed = next.messageDeadline(room,actual.copy(expiresAt = row.expiresAt),at)
        check(!reviewed.bodyCovered && (reviewed.expiresAt ?: 0L) > at && reviewed.expiresAt != Long.MAX_VALUE)
        if (next !== this) save(next)
        return SealedReveal(line = PrivateText.reviewed(reviewed,log,at))
    }
    check(!row.waitingForRead)
    return OpenedLocalText.consume(owner,room,row,at,elapsed,forget)?.let { SealedReveal(viewer = it) }
}

internal class PrivateView(
    val mine: TransparencyStatus, val other: TransparencyStatus, val size: Int, val root: String,
    val witnessed: Boolean, val ready: Boolean, val status: SealedStatus?,
    val lines: List<PrivateText> = emptyList(), val result: String? = null
) {
    override fun toString() = "PrivateView(hidden)"
}
internal class KeyLogRecord(val checkpoint: String, val conflict: Boolean) {
    init { require(checkpoint.isNotEmpty() && checkpoint.length <= 4096) }
    fun bytes() = JSONObject().put("checkpoint",checkpoint).put("conflict",conflict).toString().encodeToByteArray()
    override fun toString() = "KeyLogRecord(hidden)"
    companion object {
        fun decode(bytes: ByteArray): KeyLogRecord {
            val value = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(value.length()==2)
            return KeyLogRecord(value.get("checkpoint") as String, value.get("conflict") as Boolean)
        }
    }
}

internal fun sealedRequestFields(path: String, token: String?, payload: JSONObject): Map<String,String> {
    val keys = when (path) {
        "send" -> setOf("id","mailbox","access","data")
        "provision" -> setOf("mailbox","read","access")
        "poll", "revoke" -> setOf("mailbox","read")
        "ack" -> setOf("mailbox","read","ids")
        else -> throw IllegalArgumentException("Unsupported mailbox operation")
    }
    require(payload.keys().asSequence().toSet() == keys)
    require((path == "send") == (token == null))
    return buildMap {
        put("Content-Type","application/json")
        put("Accept","application/json")
        put("Accept-Encoding","identity")
        put("User-Agent","Vellivex")
        put("Connection","close")
        put("Cache-Control","no-store")
        if (token != null) {
            require(token.length in 1..8192 && token.all { it.code in 33..126 })
            put("Authorization","Bearer "+token)
        }
    }
}

// Never receive the Matrix session or its headers in the anonymous deposit API.
// Distinct TLS context, no redirects, cookies, shared application cache or retry route.
internal object PrivateDrop {
    fun deposit(payload: JSONObject) {
        val result = exchange("send", null, payload)
        require(result.opt("ok")==true)
    }
    fun manage(path: String, token: String, payload: JSONObject): JSONObject =
        exchange(path,token,payload).also { if (path!="poll") require(it.opt("ok")==true) }
    private fun exchange(path: String, token: String?, payload: JSONObject): JSONObject {
        val headers=sealedRequestFields(path,token,payload)
        val bytes=payload.toString().encodeToByteArray()
        require(bytes.size in 1..100000)
        check(CookieHandler.getDefault()==null)
        val link=URL(SEALED_ORIGIN+"/_synapse/client/vellivex/sealed/v1/"+path).openConnection() as HttpsURLConnection
        try {
            if (path=="send") {
                link.sslSocketFactory=SSLContext.getInstance("TLS").apply { init(null,null,null) }.socketFactory
            }
            link.requestMethod="POST"
            link.doOutput=true
            link.instanceFollowRedirects=false
            link.useCaches=false
            link.connectTimeout=9000
            link.readTimeout=12000
            headers.forEach { (k,v) -> link.setRequestProperty(k,v) }
            link.setFixedLengthStreamingMode(bytes.size)
            link.outputStream.use { it.write(bytes) }
            check(link.responseCode==200 && link.contentType?.substringBefore(';')?.trim()=="application/json")
            val limit=if (path=="poll") 1_048_576 else 4096
            val buffer=ByteArrayOutputStream()
            link.inputStream.use { input ->
                val block=ByteArray(8192)
                while(true) {
                    val n=input.read(block)
                    if(n<0) break
                    require(n>0 && buffer.size()+n<=limit)
                    buffer.write(block,0,n)
                }
            }
            return JSONObject(buffer.toByteArray().decodeToString(throwOnInvalidSequence=true))
        } finally { bytes.fill(0); link.disconnect() }
    }
}
