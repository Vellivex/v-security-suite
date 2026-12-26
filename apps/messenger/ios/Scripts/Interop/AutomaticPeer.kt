// SPDX-License-Identifier: AGPL-3.0-only
package com.vellivex.messenger

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// Synthetic direct and group conversations. No accounts, network, disk state or credentials.
private const val ROOM = "!room:fixture.test"
private const val A = "@alpha:fixture.test"
private const val B = "@bravo:fixture.test"
private const val NOTE = "fixture.test/log\n1\nfixture-checkpoint\n\nsigned note fixture\n"
private const val TAG = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

private class AndroidPeer {
    private lateinit var conversation: AutomaticConversation
    private var sequence = 0
    private var roster = RosterPeer(B)

    private fun message(input: JSONObject): JSONObject {
        val body = input.getString("text")
        require(body.isNotBlank() && body.encodeToByteArray().size <= 4_096)
        if (input.has("duration")) {
            val timer = requireNotNull(ChatExpiry.fromMillis(input.getString("duration").toLong()))
            return timedTextContent(body, timer)
        }
        return JSONObject().put("msgtype", "m.text").put("body", body)
    }

    private fun media(input: JSONObject, result: JSONObject, now: Long): JSONObject {
        val data = Base64.getDecoder().decode(input.getString("bytes"))
        require(data.size in 1..65536)
        val encoder = Base64.getEncoder()
        val timer = if (input.has("duration")) {
            requireNotNull(ChatExpiry.fromMillis(input.getString("duration").toLong()))
        } else null
        val once = input.optString("once") == "yes"
        require(!once || timer == null)
        fun recordClaim(ticket: ViewOnceTicket) {
            // No service calls. Compare a recipient-specific synthetic claim across both clients.
            val claim = ticket.claimFor("@receiver:fixture.test")
            check(claim.getString("action") == "claim")
            result.put("claim",claim.getString("token"))
        }
        if (input.getString("op") == "mediaSeal") {
            val size = data.size.toLong()
            val meta = when (input.getString("kind")) {
                "photo" -> attachmentMetadata("photo.jpg","image/jpeg",size,false,null)
                "pdf" -> attachmentMetadata("document.pdf","application/pdf",size,false,null)
                "document" -> attachmentMetadata("document.txt","text/plain",size,false,null)
                "voice" -> attachmentMetadata("voice.m4a","audio/mp4",size,true,1000)
                "video" -> attachmentMetadata("video.mp4","video/mp4",size,false,null)
                else -> error("Expected synthetic media")
            }
            val upload = MatrixMediaUpload.seal(data)
            val file = upload.fileAt("mxc://fixture.test/sample")
            val content = if (once) {
                val epoch = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 42 })
                val envelope = viewOnceContent(meta,file,epoch)
                recordClaim(checkNotNull(parseViewOnce(envelope,"fixture.test")?.ticket))
                envelope
            } else if (timer == null) mediaContent(meta,"",file)
                else timedMediaContent(meta,"",file,timer,"fixture.test")
            return result.put("packet",content.toString()).put("bytes",encoder.encodeToString(upload.bytes))
        }
        val content = JSONObject(input.getString("packet"))
        val parsed = checkNotNull(parseProtectedMedia(content,now,"fixture.test",now))
        check(parsed.expiresAt == timer?.let { now + it.millis })
        check(!parsed.forwarded && !parsed.profile && (parsed.media.ticket != null) == once)
        if (once) recordClaim(checkNotNull(parsed.media.ticket))
        if (timer != null) {
            check(parseProtectedMedia(content,now,"fixture.test",now+timer.millis) == null)
            result.put("duration",timer.millis.toString())
        }
        check(parsed.media.meta.size == data.size.toLong())
        return result.put("bytes",encoder.encodeToString(parsed.media.file.decrypt(data)))
    }

    private fun acceptMail(post: JSONObject, now: Long, result: JSONObject): String {
        val box = conversation.sealedMailbox()
        val keys = box.provision()
        check(post.length() == 4 && post.getString("mailbox") == keys.getString("mailbox") &&
            post.getString("access") == keys.getString("access"))
        val entry = JSONObject().put("id",post.getString("id")).put("data",post.getString("data"))
        val response = JSONObject().put("messages",JSONArray().put(entry)).put("more",false)
        val existing = box.rows(now).map { it.id }.toSet()
        val ack = checkNotNull(box.receiveChecked(response,now,checkNotNull(box.poll()),"") { check(it == NOTE) })
        check(ack.getJSONArray("ids").getString(0) == post.getString("id"))
        val row = box.rows(now).single { !it.own && it.id !in existing }
        if (row.content.has(PRIVATE_ROSTER_FIELD)) {
            roster.receive(conversation.pair.peer,row.content,now,result)
            check(result.getBoolean("accepted") && result.getString("expires").toLong() == row.expires)
            return ""
        }
        if (row.content.has(EXPIRY_FIELD)) {
            val card = parseTimedCard(row.content, row.at, now)
            if (card != null) {
                check(card.expiresAt == row.expires)
                result.put("duration", (row.expires - row.at).toString())
                return checkNotNull(card.point).geoUri
            }
            val timed = checkNotNull(parseTimedText(row.content, row.at))
            check(timed.expiresAt == row.expires)
            result.put("duration", (row.expires - row.at).toString())
            return timed.text
        }
        if (row.content.optString("msgtype") == "m.location") {
            return checkNotNull(MessengerLocation.parse(row.content.getString("geo_uri"))).geoUri
        }
        return row.content.getString("body")
    }

    fun command(input: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val result = JSONObject().put("ok",true)
        fun emit(item: AutomaticPacket?) {
            if (item == null) return
            result.put("packet", item.content())
            conversation.delivered(item)
        }
        when (input.getString("op")) {
            "callLink" -> {
                val room = MessengerRoom("@second:fixture.test",input.getString("room"))
                val value = checkNotNull(MessengerCallLink.parse(input.getString("url")))
                check(value.resolve(listOf(room),now) === room)
                return result.put("url",MessengerCallLink.create(room,now,CallLinkDuration.Hour))
            }
            "contactQR" -> {
                val card = MessengerContactCode.from(input.getString("owner"), input.getString("ownerKey"),
                    input.getString("peer"), input.getString("peerKey"))
                return result.put("qr",card.qr).put("comparison",card.check(input.getString("scan"),card).name)
            }
            "roster" -> return roster.command(input,result,now)
            "mediaSeal", "mediaOpen" -> return media(input,result,now)
            "start" -> {
                val pair = when (input.getString("side")) {
                    "a" -> ProtectedPair(A,B,ROOM,"A","B",TAG,TAG)
                    "b" -> ProtectedPair(B,A,ROOM,"B","A",TAG,TAG)
                    else -> error("Unknown fixture")
                }
                roster = RosterPeer(pair.owner)
                conversation = AutomaticConversation.start(pair)
                sequence = 0
                emit(conversation.next(now))
            }
            "receive" -> {
                val packet = requireNotNull(AutomaticPacket.read(JSONObject(input.getString("packet"))))
                val pair = conversation.pair
                check(packet.sender == pair.peer && packet.recipient == pair.owner && packet.tag == pair.tag)
                val event = AutomaticEvent(packet,"\$event" + sequence++,now,Long.MAX_VALUE,false)
                conversation.ingest(listOf(event),now)
                check(!conversation.incomplete)
                if (packet.kind == "data") result.put("text",checkNotNull(conversation.clear(event,now)).getString("body"))
                emit(conversation.next(now))
            }
            "send" -> emit(conversation.seal(message(input),now,Long.MAX_VALUE))
            "setup" -> {
                conversation.sealedMailbox().provision()
                emit(conversation.sealedSetup(now,NOTE,""))
            }
            "sealedSend", "sealedRoster" -> {
                val box = conversation.sealedMailbox()
                val content = if (input.getString("op") == "sealedRoster")
                    roster.take(conversation.pair.peer,now) else message(input)
                val mail = box.prepare(content,now,NOTE,"",newSealedReference())
                result.put("packet",mail.body.toString())
                box.sent(mail.id,now)
            }
            "sealedReceive" -> result.put("text",acceptMail(JSONObject(input.getString("packet")),now,result))
            "reload" -> {
                val state = conversation.save()
                try { conversation = AutomaticConversation.open(conversation.pair,state) }
                finally { state.fill(0) }
            }
            else -> error("Unknown operation")
        }
        return result.put("ready",conversation.ready)
            .put("sealed",conversation.ready && conversation.sealedMailbox().status().automaticReady)
    }
}

fun main() {
    val peer = AndroidPeer()
    System.`in`.bufferedReader(Charsets.UTF_8).forEachLine { line ->
        val response = try {
            require(line.length <= 200_000)
            peer.command(JSONObject(line)).toString()
        } catch (_: Exception) { """{"ok":false}""" }
        println(response)
        System.out.flush()
    }
}
